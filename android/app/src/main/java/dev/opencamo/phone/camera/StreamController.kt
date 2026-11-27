package dev.opencamo.phone.camera

import android.content.Context
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.MeteringRectangle
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.util.Size
import android.view.Surface
import java.io.ByteArrayOutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.math.min

/**
 * Single-slot frame channel: [publish] overwrites the previous frame and wakes every reader
 * (latest-frame-wins, frames are dropped, never queued).
 */
class FrameHub {

    /** A published frame, its monotonic sequence number and the configuration epoch it belongs to. */
    class Frame(val data: ByteArray, val sequence: Long, val epoch: Long)

    private val lock = ReentrantLock()
    private val frameAvailable = lock.newCondition()
    private var latest: Frame? = null
    private var published = 0L

    /** Sequence number of the most recent publish, used to skip frames older than a session. */
    val sequence: Long
        get() = lock.withLock { published }

    fun latest(): ByteArray? = lock.withLock { latest?.data }

    fun publish(frame: ByteArray, epoch: Long) {
        lock.withLock {
            latest = Frame(frame, ++published, epoch)
            frameAvailable.signalAll()
        }
    }

    /**
     * Waits for a frame newer than [afterSequence] (and produced by a configuration at least
     * [minEpoch]) for at most [timeoutMs] milliseconds.
     */
    fun awaitNext(
        afterSequence: Long,
        timeoutMs: Long,
        minEpoch: Long = 0L,
    ): Frame? = lock.withLock {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000
        try {
            while (!Thread.currentThread().isInterrupted && !isNewer(latest, afterSequence, minEpoch)) {
                val remaining = deadline - System.nanoTime()
                if (remaining <= 0) return null
                frameAvailable.awaitNanos(remaining)
            }
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            return null
        }
        if (Thread.currentThread().isInterrupted) null else latest
    }

    private fun isNewer(frame: Frame?, afterSequence: Long, minEpoch: Long): Boolean =
        frame != null && frame.sequence > afterSequence && frame.epoch >= minEpoch

    fun clear() {
        lock.withLock { latest = null }
    }

    private companion object {
        const val WAIT_POLL_MS = 250L
    }
}

/**
 * Camera2 pipeline: one camera open at a time, a repeating YUV request (optionally with a preview
 * surface), touch-to-focus/AE metering, zoom, and per-configuration frame-rate measurement.
 *
 * Camera2 is used instead of CameraX because some sensors are openable but absent from
 * `cameraIdList`, and because the wire protocol promises the exact requested resolution.
 */
class StreamController(
    context: Context,
    private val displayRotationDegrees: Int,
) {
    val hub = FrameHub()

    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val thread = HandlerThread("opencamo-camera").apply { start() }
    private val handler = Handler(thread.looper)
    private val encoder = Executors.newSingleThreadExecutor { r -> Thread(r, "opencamo-encode") }

    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var reader: ImageReader? = null
    private var previewSurface: Surface? = null
    private var current: ActiveConfig? = null

    @Volatile
    private var released = false

    /** Measured delivery rate per "<camera>:<w>x<h>", EWMA over one-second windows. */
    private val measured = ConcurrentHashMap<String, Double>()

    @Volatile
    var lastError: String? = null
        private set

    private var lastAfState = -1
    private var lastLensDistance = -1f
    private val focusTrace = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(
            session: CameraCaptureSession,
            request: CaptureRequest,
            result: android.hardware.camera2.TotalCaptureResult,
        ) {
            val state = result.get(android.hardware.camera2.CaptureResult.CONTROL_AF_STATE) ?: return
            val lens = result.get(android.hardware.camera2.CaptureResult.LENS_FOCUS_DISTANCE) ?: return
            if (state != lastAfState || kotlin.math.abs(lens - lastLensDistance) > 0.03f) {
                lastAfState = state
                lastLensDistance = lens
                Log.i(TAG, "afState=$state lens=$lens")
            }
        }
    }

    private val pendingImage = AtomicReference<Image?>(null)
    private val pendingEpoch = AtomicLong()
    private val encoding = AtomicBoolean(false)

    private class ActiveConfig(
        val camera: CameraDescriptor,
        val size: Size,
        val fps: Int,
        val rotation: Int,
        val epoch: Long,
    ) {
        /** True when the size is only available as a HAL JPEG (full-resolution sensor mode). */
        val jpegOnly: Boolean = camera.sizes.none { it.width == size.width && it.height == size.height }
        var zoom: Float = 1.0f
        var hdr: Boolean = false
        /** Manual lens position in diopters; null keeps AF. */
        var manualFocus: Float? = null
        /** Tap-to-focus metering region; when set, AF locks there instead of hunting. */
        var focusRegion: MeteringRectangle? = null
        val key: String get() = "${camera.id}:${size.width}x${size.height}:$fps"
        val sizeKey: String get() = "${camera.id}:${size.width}x${size.height}"
    }

    private val epochCounter = AtomicLong()

    // ------------------------------------------------------------------------------ public API

    /** (Re)binds the camera for the given configuration. Returns immediately. */
    fun configure(camera: CameraDescriptor, size: Size, fps: Int) {
        handler.post {
            if (released) return@post
            val config = ActiveConfig(
                camera = camera,
                size = size,
                fps = fps,
                rotation = computeRotation(camera),
                epoch = epochCounter.incrementAndGet(),
            )
            if (current?.key == config.key && session != null) return@post
            current = config
            hub.clear()
            startSession(config)
        }
    }

    /** Starts a preview surface (or null to drop it) and rebinds the current configuration. */
    fun attachPreview(surface: Surface?) {
        handler.post {
            if (released) return@post
            previewSurface = surface
            current?.let { startSession(it) }
        }
    }

    /** Focuses (AF + AE) at normalized coordinates of the streamed image. */
    fun focusAt(normalizedX: Double, normalizedY: Double) {
        handler.post { doFocus(normalizedX, normalizedY) }
    }

    /** Restores continuous auto focus/exposure without a metering region. */
    fun focusAuto() {
        val config = current ?: return
        handler.post {
            lastError = null
            config.manualFocus = null
            config.focusRegion = null
            val ses = session ?: return@post
            val dev = device ?: return@post
            val request = buildRepeatingRequest(dev, config) ?: return@post
            ses.setRepeatingRequest(request, null, handler)
        }
    }

    /** Sets the zoom ratio (clamped to the camera's range); returns the applied value. */
    fun setZoom(ratio: Float): Float? {
        val config = current ?: return null
        val range = config.camera.zoomRange ?: return null
        val clamped = ratio.coerceIn(range.lower, range.upper)
        handler.post {
            config.zoom = clamped
            val dev = device ?: return@post
            val ses = session ?: return@post
            val request = buildRepeatingRequest(dev, config) ?: return@post
            ses.setRepeatingRequest(request, null, handler)
        }
        return clamped
    }

    fun activeCamera(): CameraDescriptor? = current?.camera

    /** Epoch of the configuration requested by the last [configure] call. */
    fun currentEpoch(): Long = current?.epoch ?: 0L

    fun activeSize(): Size? = current?.size

    fun activeFps(): Int? = current?.fps

    fun activeZoom(): Float = current?.zoom ?: 1f

    fun hdrEnabled(): Boolean = current?.hdr ?: false

    fun manualFocus(): Float? = current?.manualFocus

    /** Manual focus by distance (diopters, 0 = infinity); null when the camera has a fixed lens. */
    fun setFocusDistance(diopters: Float): Float? {
        val config = current ?: return null
        val max = config.camera.minFocusDistance
        if (max <= 0f) return null
        val clamped = diopters.coerceIn(0f, max)
        handler.post {
            config.manualFocus = clamped
            config.focusRegion = null
            val dev = device ?: return@post
            val ses = session ?: return@post
            val request = buildRepeatingRequest(dev, config) ?: return@post
            runCatching { ses.setRepeatingRequest(request, null, handler) }
        }
        return clamped
    }

    /** Enables HDR (CONTROL_SCENE_MODE_HDR or the HAL's vendor key). Returns null when unsupported. */
    fun setHdr(enabled: Boolean): Boolean? {
        val config = current ?: return null
        if (config.camera.hdrMechanism == null) return null
        handler.post {
            config.hdr = enabled
            val dev = device ?: return@post
            val ses = session ?: return@post
            val request = buildRepeatingRequest(dev, config) ?: return@post
            runCatching { ses.setRepeatingRequest(request, null, handler) }
        }
        return enabled
    }

    private fun vendorHdrKey(camera2Id: String, name: String): CaptureRequest.Key<Int>? {
        val characteristics = cameraManager.getCameraCharacteristics(camera2Id)
        @Suppress("UNCHECKED_CAST")
        return characteristics.availableCaptureRequestKeys
            .firstOrNull { it.name == name } as? CaptureRequest.Key<Int>
    }

    fun supportsZoom(): Boolean = current?.camera?.zoomRange != null

    fun measuredFps(size: Size): Double? = measured[current?.camera?.id + ":" + size.width + "x" + size.height]

    fun measuredFps(camera: CameraDescriptor, size: Size): Double? =
        measured["${camera.id}:${size.width}x${size.height}"]

    /** Latest JPEG, or null when nothing has been published yet. */
    fun latestFrame(): ByteArray? = hub.latest()

    fun release() {
        released = true
        handler.post {
            runCatching { session?.stopRepeating() }
            runCatching { session?.close() }
            runCatching { device?.close() }
            session = null
            device = null
            reader?.close()
            reader = null
            pendingImage.getAndSet(null)?.close()
            hub.clear()
            thread.quitSafely()
        }
        encoder.shutdown()
    }

    // --------------------------------------------------------------------------------- pipeline

    private fun computeRotation(camera: CameraDescriptor): Int =
        (camera.sensorOrientation - displayRotationDegrees + 360) % 360

    private fun startSession(config: ActiveConfig) {
        val dev = device
        if (dev != null && dev.id == config.camera.camera2Id) {
            createSession(dev, config)
            return
        }
        closeCamera()
        try {
            @Suppress("MissingPermission")
            cameraManager.openCamera(config.camera.camera2Id, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    device = camera
                    if (current?.key == config.key && !released) createSession(camera, config)
                }

                override fun onDisconnected(camera: CameraDevice) {
                    lastError = "camera ${config.camera.camera2Id} disconnected"
                    camera.close()
                    if (device === camera) device = null
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    lastError = "camera ${config.camera.camera2Id} error $error"
                    Log.e(TAG, "open error $error for ${config.camera.camera2Id}")
                    camera.close()
                    if (device === camera) device = null
                }
            }, handler)
        } catch (e: Exception) {
            lastError = "cannot open camera ${config.camera.camera2Id}: ${e.message}"
            Log.e(TAG, lastError, e)
        }
    }

    private fun createSession(dev: CameraDevice, config: ActiveConfig) {
        runCatching { session?.stopRepeating() }
        runCatching { session?.close() }
        session = null
        reader?.close()
        pendingImage.getAndSet(null)?.close()

        val format = if (config.jpegOnly) ImageFormat.JPEG else ImageFormat.YUV_420_888
        val newReader = try {
            ImageReader.newInstance(
                config.size.width,
                config.size.height,
                format,
                BUFFER_COUNT,
            )
        } catch (e: Exception) {
            val message = "cannot create reader for ${config.size}: ${e.message}"
            lastError = message
            Log.e(TAG, message, e)
            return
        }
        newReader.setOnImageAvailableListener({ r -> onImageAvailable(r, config.epoch) }, handler)
        reader = newReader

        val surfaces = buildList {
            previewSurface?.takeIf { it.isValid }?.let { add(it) }
            add(newReader.surface)
        }
        try {
            dev.createCaptureSession(surfaces, object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(newSession: CameraCaptureSession) {
                    if (released) {
                        newSession.close()
                        return
                    }
                    session = newSession
                    val request = buildRepeatingRequest(dev, config)
                    if (request == null) {
                        lastError = "cannot build capture request"
                        return
                    }
                    try {
                        newSession.setRepeatingRequest(request, null, handler)
                        lastError = null
                    } catch (e: Exception) {
                        lastError = "cannot start capture: ${e.message}"
                        Log.e(TAG, lastError, e)
                    }
                }

                override fun onConfigureFailed(failed: CameraCaptureSession) {
                    if (surfaces.size > 1) {
                        // Preview + analysis may exceed the device's stream budget; retry alone.
                        Log.w(TAG, "session with preview failed, retrying without preview")
                        previewSurface = null
                        createSession(dev, config)
                    } else {
                        val message = "capture session configuration failed"
                        lastError = message
                        Log.e(TAG, message)
                    }
                }
            }, handler)
        } catch (e: Exception) {
            val message = "cannot create session: ${e.message}"
            lastError = message
            Log.e(TAG, message, e)
        }
    }

    private fun buildRepeatingRequest(dev: CameraDevice, config: ActiveConfig): CaptureRequest? {
        val target = reader?.surface ?: return null
        return try {
            val template = if (config.jpegOnly) {
                CameraDevice.TEMPLATE_STILL_CAPTURE
            } else {
                CameraDevice.TEMPLATE_PREVIEW
            }
            val builder = dev.createCaptureRequest(template)
            builder.addTarget(target)
            previewSurface?.takeIf { it.isValid }?.let { builder.addTarget(it) }
            builder.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
            config.camera.aeRangeFor(config.fps)?.let {
                builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it)
            }
            val manual = config.manualFocus
            val region = config.focusRegion
            if (manual != null && config.camera.minFocusDistance > 0f) {
                builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
                builder.set(CaptureRequest.LENS_FOCUS_DISTANCE, manual)
            } else if (region != null) {
                // AF_MODE_AUTO does not hunt: the lens stays where the last scan ended, so a tap
                // is a lock instead of being immediately undone by continuous AF.
                builder.set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(region))
                if (config.camera.autoFocus) {
                    builder.set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(region))
                    builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO)
                }
            } else if (config.camera.autoFocus) {
                builder.set(
                    CaptureRequest.CONTROL_AF_MODE,
                    CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE,
                )
            }
            val range = config.camera.zoomRange
            if (range != null) {
                builder.set(
                    CaptureRequest.CONTROL_ZOOM_RATIO,
                    config.zoom.coerceIn(range.lower, range.upper),
                )
            }
            if (config.hdr) {
                when {
                    config.camera.hdrMechanism == "scene_mode" -> builder.set(
                        CaptureRequest.CONTROL_SCENE_MODE,
                        android.hardware.camera2.CameraMetadata.CONTROL_SCENE_MODE_HDR,
                    )
                    config.camera.hdrMechanism?.startsWith("vendor:") == true -> {
                        val name = config.camera.hdrMechanism.removePrefix("vendor:")
                        vendorHdrKey(config.camera.camera2Id, name)?.let { builder.set(it, 1) }
                    }
                }
            }
            if (config.jpegOnly) {
                // The HAL writes EXIF orientation; the bytes are passed through untouched.
                @Suppress("DEPRECATION")
                builder.set(CaptureRequest.JPEG_ORIENTATION, config.rotation)
            }
            builder.build()
        } catch (e: Exception) {
            Log.e(TAG, "request build failed", e)
            null
        }
    }

    private fun onImageAvailable(imageReader: ImageReader, epoch: Long) {
        val image = try {
            imageReader.acquireLatestImage()
        } catch (e: Exception) {
            null
        } ?: return
        pendingImage.getAndSet(image)?.close()
        pendingEpoch.set(epoch)
        if (encoding.compareAndSet(false, true)) {
            encoder.execute { encodePending() }
        }
    }

    private fun encodePending() {
        while (true) {
            val image = pendingImage.getAndSet(null)
            if (image == null) {
                encoding.set(false)
                if (pendingImage.get() != null && encoding.compareAndSet(false, true)) continue
                return
            }
            val config = current
            val epoch = pendingEpoch.get()
            try {
                if (config != null && config.epoch == epoch) {
                    val jpeg = if (config.jpegOnly) readJpeg(image) else imageToJpeg(image, config.rotation)
                    if (jpeg != null) {
                        hub.publish(jpeg, config.epoch)
                        recordFrame(config)
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "frame dropped: ${e.message}")
            } finally {
                image.close()
            }
        }
    }

    /** One-second EWMA of published frames for the active configuration. */
    private fun recordFrame(config: ActiveConfig) {
        synchronized(frameCounter) {
            val now = SystemClock.elapsedRealtime()
            frameCounter.count++
            val elapsed = now - frameCounter.windowStart
            if (elapsed >= 1000) {
                val fps = frameCounter.count * 1000.0 / elapsed
                val previous = measured[config.sizeKey]
                measured[config.sizeKey] = previous?.let { it * 0.6 + fps * 0.4 } ?: fps
                frameCounter.count = 0
                frameCounter.windowStart = now
            }
        }
    }

    private val frameCounter = FrameCounter()

    private class FrameCounter {
        var windowStart = SystemClock.elapsedRealtime()
        var count = 0
    }

    /** HAL-encoded JPEG bytes, published as-is (full-resolution capture path). */
    private fun readJpeg(image: Image): ByteArray? {
        val buffer = image.planes.firstOrNull()?.buffer ?: return null
        val bytes = ByteArray(buffer.remaining())
        buffer.get(bytes)
        return bytes
    }

    private var nv21Buffer: ByteArray = ByteArray(0)
    private var planeY: ByteArray = ByteArray(0)
    private var planeU: ByteArray = ByteArray(0)
    private var planeV: ByteArray = ByteArray(0)
    private val jpegOutput = ByteArrayOutputStream(256 * 1024)

    private fun imageToJpeg(image: Image, rotation: Int): ByteArray? {
        val width = image.width
        val height = image.height
        if (width <= 0 || height <= 0) return null
        val outWidth = if (rotation % 180 == 0) width else height
        val outHeight = if (rotation % 180 == 0) height else width
        val needed = outWidth * outHeight * 3 / 2
        if (nv21Buffer.size != needed) nv21Buffer = ByteArray(needed)
        fillNv21(image, rotation, outWidth, outHeight, nv21Buffer)
        jpegOutput.reset()
        YuvImage(nv21Buffer, ImageFormat.NV21, outWidth, outHeight, null)
            .compressToJpeg(Rect(0, 0, outWidth, outHeight), JPEG_QUALITY, jpegOutput)
        return jpegOutput.toByteArray()
    }

    /** Copies a plane's mapped range into [target] (reused buffer, resized when the frame changes). */
    private fun copyPlane(buffer: java.nio.ByteBuffer, target: ByteArray): ByteArray {
        val size = buffer.remaining()
        val out = if (target.size == size) target else ByteArray(size)
        buffer.position(0)
        buffer.get(out, 0, size)
        return out
    }

    /**
     * Copies YUV_420_888 into NV21 with a clockwise rotation folded into the index math.
     *
     * Each plane is bulk-copied first: HAL plane buffers are not guaranteed to cover
     * `rowStride * height`, and indexed reads past the mapping crash inside the direct-buffer peek.
     * Rotation then only touches plain arrays.
     */
    private fun fillNv21(image: Image, rotation: Int, outWidth: Int, outHeight: Int, out: ByteArray) {
        val width = image.width
        val height = image.height
        val planes = image.planes
        if (planes.size < 3) return
        val yPlane = planes[0]
        val uPlane = planes[1]
        val vPlane = planes[2]
        planeY = copyPlane(yPlane.buffer, planeY)
        planeU = copyPlane(uPlane.buffer, planeU)
        planeV = copyPlane(vPlane.buffer, planeV)

        val yRow = yPlane.rowStride
        val yPix = yPlane.pixelStride
        val chromaWidth = width / 2
        val chromaHeight = height / 2
        val uRow = uPlane.rowStride
        val uPix = uPlane.pixelStride
        val vRow = vPlane.rowStride
        val vPix = vPlane.pixelStride

        fun yAt(row: Int, col: Int): Byte {
            val index = row * yRow + col * yPix
            return if (index >= 0 && index < planeY.size) planeY[index] else 0
        }

        when (rotation) {
            0 -> for (row in 0 until height) {
                val to = row * outWidth
                for (col in 0 until width) out[to + col] = yAt(row, col)
            }
            180 -> for (row in 0 until height) {
                val to = (height - 1 - row) * outWidth
                for (col in 0 until width) out[to + width - 1 - col] = yAt(row, col)
            }
            90 -> for (row in 0 until height) {
                val toCol = outWidth - 1 - row
                for (col in 0 until width) out[col * outWidth + toCol] = yAt(row, col)
            }
            270 -> for (row in 0 until height) {
                for (col in 0 until width) out[(outHeight - 1 - col) * outWidth + row] = yAt(row, col)
            }
        }

        val uvOffset = outWidth * outHeight
        for (row in 0 until chromaHeight) {
            val uBase = row * uRow
            val vBase = row * vRow
            for (col in 0 until chromaWidth) {
                val uIndex = uBase + col * uPix
                val vIndex = vBase + col * vPix
                val u = if (uIndex in planeU.indices) planeU[uIndex] else 0
                val v = if (vIndex in planeV.indices) planeV[vIndex] else 0
                when (rotation) {
                    90 -> {
                        val index = uvOffset + col * outWidth + (outWidth / 2 - 1 - row) * 2
                        out[index] = v
                        out[index + 1] = u
                    }
                    180 -> {
                        val index = uvOffset + (height / 2 - 1 - row) * outWidth +
                            (outWidth / 2 - 1 - col) * 2
                        out[index] = v
                        out[index + 1] = u
                    }
                    270 -> {
                        val index = uvOffset + (outHeight / 2 - 1 - col) * outWidth + row * 2
                        out[index] = v
                        out[index + 1] = u
                    }
                    else -> {
                        val index = uvOffset + row * outWidth + col * 2
                        out[index] = v
                        out[index + 1] = u
                    }
                }
            }
        }
    }

    // ------------------------------------------------------------------------------------ focus

    private fun doFocus(normalizedX: Double, normalizedY: Double) {
        val config = current ?: return
        config.manualFocus = null
        val dev = device ?: return
        val ses = session ?: return
        val target = reader?.surface ?: return
        val region = meteringRegion(config, normalizedX, normalizedY) ?: return
        config.focusRegion = region
        try {
            // Lock the repeating request onto the tapped region first, then fire a single scan.
            buildRepeatingRequest(dev, config)?.let { ses.setRepeatingRequest(it, focusTrace, handler) }
            val builder = dev.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
            builder.addTarget(target)
            previewSurface?.takeIf { it.isValid }?.let { builder.addTarget(it) }
            builder.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
            builder.set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(region))
            config.camera.aeRangeFor(config.fps)?.let {
                builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it)
            }
            if (config.camera.autoFocus) {
                builder.set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(region))
                builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO)
                builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START)
            }
            builder.set(
                CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER,
                CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER_START,
            )
            val range = config.camera.zoomRange
            if (range != null) {
                builder.set(
                    CaptureRequest.CONTROL_ZOOM_RATIO,
                    config.zoom.coerceIn(range.lower, range.upper),
                )
            }
            ses.capture(builder.build(), focusTrace, handler)
            Log.i(
                TAG,
                "focus at ${"%.2f".format(normalizedX)},${"%.2f".format(normalizedY)} " +
                    "region=$region af=${config.camera.autoFocus}",
            )
        } catch (e: Exception) {
            Log.w(TAG, "focus failed: ${e.message}")
        }
    }

    /** Builds a metering rectangle from normalized coordinates of the streamed (upright) image. */
    private fun meteringRegion(
        config: ActiveConfig,
        normalizedX: Double,
        normalizedY: Double,
    ): MeteringRectangle? {
        val active = config.camera.activeArray
        if (active.width() <= 0 || active.height() <= 0) return null
        val (sx, sy) = when (config.rotation) {
            90 -> normalizedY to (1.0 - normalizedX)
            180 -> (1.0 - normalizedX) to (1.0 - normalizedY)
            270 -> (1.0 - normalizedY) to normalizedX
            else -> normalizedX to normalizedY
        }
        val centerX = active.left + (sx.coerceIn(0.0, 1.0) * active.width()).toInt()
        val centerY = active.top + (sy.coerceIn(0.0, 1.0) * active.height()).toInt()
        val side = (min(active.width(), active.height()) * METERING_FRACTION).toInt()
        val left = (centerX - side / 2).coerceIn(active.left, active.right - side)
        val top = (centerY - side / 2).coerceIn(active.top, active.bottom - side)
        return MeteringRectangle(left, top, side, side, MeteringRectangle.METERING_WEIGHT_MAX)
    }

    // ---------------------------------------------------------------------------------- teardown

    private fun closeCamera() {
        runCatching { session?.stopRepeating() }
        runCatching { session?.close() }
        runCatching { device?.close() }
        session = null
        device = null
    }

    private companion object {
        const val TAG = "StreamController"
        const val JPEG_QUALITY = 85
        const val BUFFER_COUNT = 2
        const val METERING_FRACTION = 0.12
    }
}
