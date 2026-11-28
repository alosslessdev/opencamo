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
        // timeoutMs <= 0 means "wait indefinitely" (stream sessions); a positive value is a
        // deadline (snapshots).
        val deadline = if (timeoutMs > 0) System.nanoTime() + timeoutMs * 1_000_000 else 0L
        try {
            while (!Thread.currentThread().isInterrupted && !isNewer(latest, afterSequence, minEpoch)) {
                if (timeoutMs > 0) {
                    val remaining = deadline - System.nanoTime()
                    if (remaining <= 0) return null
                    frameAvailable.awaitNanos(remaining)
                } else {
                    frameAvailable.await(WAIT_POLL_MS, java.util.concurrent.TimeUnit.MILLISECONDS)
                }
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

/** When an explicit focus pick should freeze the lens. */
enum class FocusLockPolicy {
    /** Lock after a tap/API pick and release when the locked area stops looking like the subject. */
    IMPLICIT,

    /** Stay locked until an explicit unlock or auto-focus. */
    ALWAYS,

    /** Never lock: explicit picks only move the AF metering region. */
    OFF,
}

/** Luma statistics of the locked region and of the whole frame. */
class RegionStats(
    val regionMean: Float,
    val regionStd: Float,
    val frameMean: Float,
)

/** Automatic-exposure metering strategy. */
enum class MeteringMode {
    /** Meter at the focus point (tap) or the frame centre. */
    POINT,

    /** Full-frame matrix metering (no AE region). */
    SCENE,

    /** Meter on the brightest area of the frame to protect highlights. */
    HIGHLIGHT,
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
    displayRotationDegrees: Int,
) {
    @Volatile
    private var displayRotationDegrees: Int = displayRotationDegrees
    val hub = FrameHub()

    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val thread = HandlerThread("opencamo-camera").apply { start() }
    private val handler = Handler(thread.looper)
    private val encoder = Executors.newSingleThreadExecutor { r -> Thread(r, "opencamo-encode") }

    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    /** Guards against callbacks from a session that has already been replaced. */
    private var sessionGeneration = 0
    private var reader: ImageReader? = null
    /** Preview surface the current session was configured with (requests must match it). */
    @Volatile
    private var sessionPreviewSurface: Surface? = null
    private var previewSurface: Surface? = null
    private var current: ActiveConfig? = null

    @Volatile
    private var released = false

    /** Measured delivery rate per "<camera>:<w>x<h>", EWMA over one-second windows. */
    private val measured = ConcurrentHashMap<String, Double>()

    @Volatile
    var lastError: String? = null
        private set

    /** Age (capture -> publish) and encode time of the most recent frame, for latency work. */
    @Volatile
    var lastFrameAgeMs: Int = 0
        private set

    @Volatile
    var lastEncodeMs: Int = 0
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
            val config = current
            if (config != null && config.pendingLock &&
                (state == android.hardware.camera2.CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED ||
                    state == android.hardware.camera2.CaptureResult.CONTROL_AF_STATE_PASSIVE_FOCUSED)
            ) {
                lockFocusAtCurrentLens(config, lens)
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
        @Volatile var rotation: Int,
        val epoch: Long,
    ) {
        /** True when the size is only available as a HAL JPEG (full-resolution sensor mode). */
        val jpegOnly: Boolean = camera.sizes.none { it.width == size.width && it.height == size.height }
        @Volatile var zoom: Float = 1.0f
        @Volatile var hdr: Boolean = false
        /** Manual lens position in diopters; null keeps AF. */
        @Volatile var manualFocus: Float? = null
        /** Tap-to-focus metering region; when set, AF locks there instead of hunting. */
        @Volatile var focusRegion: MeteringRectangle? = null
        /** AE compensation index (0 = no bias). */
        @Volatile var evIndex: Int = 0
        /** AE lock (holds the exposure the auto loop settled on). */
        @Volatile var aeLock: Boolean = false
        /** Manual exposure; both set together, null keeps the auto loop. */
        @Volatile var manualIso: Int? = null
        @Volatile var manualShutterNs: Long? = null
        /** AE-only region (separate from the AF lock region). */
        @Volatile var torch: Boolean = false
        @Volatile var aeRegion: MeteringRectangle? = null
        @Volatile var meteringMode: MeteringMode = MeteringMode.POINT
        /** Set while an explicit focus pick is being settled; the lens freezes when AF locks. */
        @Volatile var pendingLock: Boolean = false
        @Volatile var focusLocked: Boolean = false
        /** Explicit picks lock implicitly; `always` keeps it; `off` never locks. */
        @Volatile var lockPolicy: FocusLockPolicy = FocusLockPolicy.IMPLICIT
        /** Region statistics captured at lock time, used to notice the subject leaving. */
        @Volatile var lockReference: RegionStats? = null
        val key: String get() = "${camera.id}:${size.width}x${size.height}:$fps"
        val sizeKey: String get() = "${camera.id}:${size.width}x${size.height}"
    }

    private val epochCounter = AtomicLong()

    // ------------------------------------------------------------------------------ public API

    /** (Re)binds the camera for the given configuration. Returns immediately. */
    fun configure(camera: CameraDescriptor, size: Size, fps: Int) {
        handler.post {
            if (released) return@post
            val previous = current
            val config = ActiveConfig(
                camera = camera,
                size = size,
                fps = fps,
                rotation = computeRotation(camera),
                epoch = epochCounter.incrementAndGet(),
            )
            if (previous?.key == config.key && session != null) return@post
            // Keep the user's settings across a resolution/camera change on the same sensor.
            if (previous != null && previous.camera.camera2Id == camera.camera2Id) {
                config.zoom = previous.zoom
                config.hdr = previous.hdr
                config.torch = previous.torch
                config.evIndex = previous.evIndex
                config.aeLock = previous.aeLock
                config.manualIso = previous.manualIso
                config.manualShutterNs = previous.manualShutterNs
                config.manualFocus = previous.manualFocus
                config.focusRegion = previous.focusRegion
                config.aeRegion = previous.aeRegion
                config.lockPolicy = previous.lockPolicy
                config.focusLocked = previous.focusLocked
                config.meteringMode = previous.meteringMode
            }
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
        config.zoom = clamped
        handler.post { reissueRepeating(config) }
        return clamped
    }

    /** Display rotation changed (device turned): recompute the upright rotation and rebind. */
    fun setDisplayRotation(degrees: Int) {
        if (degrees == displayRotationDegrees) return
        displayRotationDegrees = degrees
        handler.post {
            val config = current ?: return@post
            val rotation = computeRotation(config.camera)
            if (rotation == config.rotation) return@post
            config.rotation = rotation
            hub.clear()
            startSession(config)
        }
    }

    fun activeCamera(): CameraDescriptor? = current?.camera

    /** Epoch of the configuration requested by the last [configure] call. */
    fun currentEpoch(): Long = current?.epoch ?: 0L

    fun activeSize(): Size? = current?.size

    fun activeFps(): Int? = current?.fps

    fun activeZoom(): Float = current?.zoom ?: 1f

    fun hdrEnabled(): Boolean = current?.hdr ?: false

    /** Torch (continuous flash) while streaming; null when the camera has no flash. */
    fun setTorch(on: Boolean): Boolean? {
        val config = current ?: return null
        if (!config.camera.hasFlash) return null
        config.torch = on
        handler.post { reissueRepeating(config) }
        return on
    }

    fun torchEnabled(): Boolean = current?.torch ?: false

    // ------------------------------------------------------------------------------ exposure

    /** Applies exposure compensation in EV; returns the value the range allows. */
    fun setExposureCompensation(ev: Float): Float? {
        val config = current ?: return null
        val camera = config.camera
        val range = camera.evRange ?: return null
        if (camera.evStep <= 0f) return null
        val index = Math.round(ev / camera.evStep).coerceIn(range.lower, range.upper)
        config.evIndex = index
        config.manualIso = null
        config.manualShutterNs = null
        handler.post { reissueRepeating(config) }
        return index * camera.evStep
    }

    fun setExposureLock(lock: Boolean): Boolean? {
        val config = current ?: return null
        config.aeLock = lock
        handler.post { reissueRepeating(config) }
        return lock
    }

    /** Manual exposure (ISO + shutter). Returns null when the camera has no MANUAL_SENSOR. */
    fun setManualExposure(iso: Int?, shutterNs: Long?): Boolean? {
        val config = current ?: return null
        if (!config.camera.manualExposure) return null
        val isoRange = config.camera.isoRange
        val shutterRange = config.camera.shutterRange
        if (iso == null && shutterNs == null) return null
        val clampedIso = iso?.let { value ->
            isoRange?.let { value.coerceIn(it.lower, it.upper) } ?: value
        }
        val clampedShutter = shutterNs?.let { value ->
            shutterRange?.let { value.coerceIn(it.lower, it.upper) } ?: value
        }
        config.manualIso = clampedIso ?: config.manualIso
        config.manualShutterNs = clampedShutter ?: config.manualShutterNs
        if (config.manualIso != null && config.manualShutterNs != null) {
            config.aeLock = false
            handler.post { reissueRepeating(config) }
        }
        return true
    }

    fun exposureAuto(): Boolean {
        val config = current ?: return false
        config.manualIso = null
        config.manualShutterNs = null
        config.evIndex = 0
        config.aeLock = false
        handler.post { reissueRepeating(config) }
        return true
    }

    fun setMeteringMode(mode: MeteringMode, x: Double? = null, y: Double? = null): Boolean {
        val config = current ?: return false
        config.meteringMode = mode
        handler.post {
            config.aeRegion = when (mode) {
                MeteringMode.SCENE -> null
                MeteringMode.POINT -> if (x != null && y != null) {
                    meteringRegion(config, x, y)
                } else {
                    config.focusRegion ?: meteringRegion(config, 0.5, 0.5)
                }
                MeteringMode.HIGHLIGHT -> brightestRegion(config) ?: config.aeRegion
            }
            reissueRepeating(config)
        }
        if (mode == MeteringMode.HIGHLIGHT) scheduleHighlightRefresh() else highlightScheduled = false
        return true
    }

    fun meteringMode(): MeteringMode? = current?.meteringMode

    fun focusLocked(): Boolean = current?.focusLocked ?: false

    fun focusLockPolicy(): FocusLockPolicy? = current?.lockPolicy

    /** Sets the implicit-lock policy (`implicit`, `always`, `off`). */
    fun setFocusLockPolicy(policy: FocusLockPolicy) {
        val config = current ?: return
        config.lockPolicy = policy
        if (policy == FocusLockPolicy.OFF) setFocusLock(false)
    }

    /** Explicit focus lock: freeze the lens where it is, or resume the AF loop. */
    fun setFocusLock(on: Boolean): Boolean {
        val config = current ?: return on
        if (on) {
            val distance = if (lastLensDistance > 0f) {
                lastLensDistance
            } else {
                config.manualFocus ?: config.camera.minFocusDistance
            }
            lockFocusAtCurrentLens(config, distance)
        } else {
            config.pendingLock = false
            config.focusLocked = false
            config.manualFocus = null
            handler.post { reissueRepeating(config) }
        }
        return on
    }

    /** Freezes AF at [distance] (diopters) so later frames cannot re-focus. */
    private fun lockFocusAtCurrentLens(config: ActiveConfig, distance: Float) {
        val max = config.camera.minFocusDistance
        if (max <= 0f) return
        val clamped = distance.coerceIn(0.001f, max)
        config.pendingLock = false
        config.focusLocked = true
        config.manualFocus = clamped
        config.lockReference = regionStats(config)
        Log.i(TAG, "focus locked at $clamped dpt")
        if (config.lockPolicy == FocusLockPolicy.IMPLICIT) scheduleSubjectWatch(config)
        handler.post { reissueRepeating(config) }
    }

    @Volatile
    private var highlightScheduled = false

    /** Re-evaluates the brightest area every couple of seconds while highlight metering is on. */
    private fun scheduleHighlightRefresh() {
        if (highlightScheduled) return
        highlightScheduled = true
        val tick = object : Runnable {
            override fun run() {
                val config = current
                if (config == null || config.meteringMode != MeteringMode.HIGHLIGHT || released) {
                    highlightScheduled = false
                    return
                }
                handler.post {
                    config.aeRegion = brightestRegion(config) ?: config.aeRegion
                    reissueRepeating(config)
                }
                handler.postDelayed(this, HIGHLIGHT_REFRESH_MS)
            }
        }
        handler.postDelayed(tick, HIGHLIGHT_REFRESH_MS)
    }

    @Volatile
    private var subjectWatchScheduled = false

    /** Watches the locked region; resumes auto focus when the subject appears to have left. */
    private fun scheduleSubjectWatch(config: ActiveConfig) {
        if (subjectWatchScheduled) return
        subjectWatchScheduled = true
        val tick = object : Runnable {
            override fun run() {
                val active = current
                if (active == null || !active.focusLocked ||
                    active.lockPolicy != FocusLockPolicy.IMPLICIT || released
                ) {
                    subjectWatchScheduled = false
                    return
                }
                val reference = active.lockReference
                val now = regionStats(active)
                if (reference != null && now != null &&
                    (kotlin.math.abs((now.regionMean - now.frameMean) -
                        (reference.regionMean - reference.frameMean)) > SUBJECT_LUMA_SHIFT ||
                        (reference.regionStd > 16f && now.regionStd < reference.regionStd * 0.35f))
                ) {
                    Log.i(
                        TAG,
                        "locked subject changed (luma ${reference.regionMean}->${now.regionMean}, " +
                            "std ${reference.regionStd}->${now.regionStd}); resuming auto focus",
                    )
                    active.pendingLock = false
                    active.focusLocked = false
                    active.manualFocus = null
                    active.lockReference = null
                    handler.post { reissueRepeating(active) }
                    subjectWatchScheduled = false
                    return
                }
                handler.postDelayed(this, SUBJECT_WATCH_MS)
            }
        }
        handler.postDelayed(tick, SUBJECT_WATCH_MS)
    }

    /** Mean/std luma of the locked region and of the whole downscaled frame. */
    private fun regionStats(config: ActiveConfig): RegionStats? {
        val jpeg = hub.latest() ?: return null
        val region = config.focusRegion ?: return null
        return try {
            val options = android.graphics.BitmapFactory.Options().apply { inSampleSize = 16 }
            val bitmap = android.graphics.BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, options)
                ?: return null
            val active = config.camera.activeArray
            // Region is in sensor coordinates; convert its centre back to image coordinates.
            val cx = (region.rect.centerX() - active.left).toDouble() / active.width()
            val cy = (region.rect.centerY() - active.top).toDouble() / active.height()
            val (nx, ny) = when (config.rotation) {
                90 -> (1.0 - cy) to cx
                180 -> (1.0 - cx) to (1.0 - cy)
                270 -> cy to (1.0 - cx)
                else -> cx to cy
            }
            val halfW = (region.rect.width().toFloat() / active.width() * bitmap.width / 2)
                .coerceAtLeast(2f)
            val halfH = (region.rect.height().toFloat() / active.height() * bitmap.height / 2)
                .coerceAtLeast(2f)
            val x0 = ((nx * bitmap.width) - halfW).toInt().coerceIn(0, bitmap.width - 1)
            val x1 = ((nx * bitmap.width) + halfW).toInt().coerceIn(x0 + 1, bitmap.width)
            val y0 = ((ny * bitmap.height) - halfH).toInt().coerceIn(0, bitmap.height - 1)
            val y1 = ((ny * bitmap.height) + halfH).toInt().coerceIn(y0 + 1, bitmap.height)
            val pixels = IntArray(bitmap.width * bitmap.height)
            bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
            bitmap.recycle()
            fun luma(index: Int): Float {
                val argb = pixels[index]
                return ((argb shr 16 and 0xFF) * 299 + (argb shr 8 and 0xFF) * 587 +
                    (argb and 0xFF) * 114) / 1000f
            }
            var regionSum = 0f
            var regionSq = 0f
            var regionCount = 0
            for (y in y0 until y1) {
                val base = y * bitmap.width
                for (x in x0 until x1) {
                    val l = luma(base + x)
                    regionSum += l
                    regionSq += l * l
                    regionCount++
                }
            }
            var frameSum = 0f
            for (i in pixels.indices) frameSum += luma(i)
            val regionMean = if (regionCount > 0) regionSum / regionCount else 0f
            val regionVar = if (regionCount > 0) {
                (regionSq / regionCount - regionMean * regionMean).coerceAtLeast(0f)
            } else {
                0f
            }
            RegionStats(
                regionMean = regionMean,
                regionStd = kotlin.math.sqrt(regionVar),
                frameMean = frameSum / pixels.size,
            )
        } catch (e: Exception) {
            Log.w(TAG, "region stats failed: ${e.message}")
            null
        }
    }

    /** Downscales the latest JPEG and returns the metering rect over the brightest cell. */
    private fun brightestRegion(config: ActiveConfig): MeteringRectangle? {
        val jpeg = hub.latest() ?: return null
        return try {
            val options = android.graphics.BitmapFactory.Options().apply { inSampleSize = 16 }
            val bitmap = android.graphics.BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, options)
                ?: return null
            val cols = 16
            val rows = 16
            val pixels = IntArray(bitmap.width * bitmap.height)
            bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
            bitmap.recycle()
            var bestSum = -1L
            var bestCol = cols / 2
            var bestRow = rows / 2
            for (row in 0 until rows) {
                for (col in 0 until cols) {
                    val x0 = col * bitmap.width / cols
                    val x1 = (col + 1) * bitmap.width / cols
                    val y0 = row * bitmap.height / rows
                    val y1 = (row + 1) * bitmap.height / rows
                    var sum = 0L
                    var count = 0
                    for (py in y0 until y1) {
                        val base = py * bitmap.width
                        for (px in x0 until x1) {
                            val argb = pixels[base + px]
                            sum += ((argb shr 16 and 0xFF) * 299 + (argb shr 8 and 0xFF) * 587 +
                                (argb and 0xFF) * 114) / 1000
                            count++
                        }
                    }
                    if (count > 0) {
                        val mean = sum / count
                        if (mean > bestSum) {
                            bestSum = mean
                            bestCol = col
                            bestRow = row
                        }
                    }
                }
            }
            val nx = (bestCol + 0.5) / cols
            val ny = (bestRow + 0.5) / rows
            meteringRegion(config, nx, ny)
        } catch (e: Exception) {
            Log.w(TAG, "highlight metering failed: ${e.message}")
            null
        }
    }

    fun exposureState(): Map<String, Any?> {
        val config = current ?: return emptyMap()
        return mapOf(
            "ev" to config.evIndex * config.camera.evStep,
            "ev_index" to config.evIndex,
            "lock" to config.aeLock,
            "iso" to config.manualIso,
            "shutter_ns" to config.manualShutterNs,
            "manual" to (config.manualIso != null && config.manualShutterNs != null),
        )
    }

    private fun reissueRepeating(config: ActiveConfig) {
        val dev = device ?: return
        val ses = session ?: return
        buildRepeatingRequest(dev, config)?.let {
            runCatching { ses.setRepeatingRequest(it, focusTrace, handler) }
        }
    }

    fun manualFocus(): Float? = current?.manualFocus

    /** Manual focus by distance (diopters, 0 = infinity); null when the camera has a fixed lens. */
    fun setFocusDistance(diopters: Float): Float? {
        val config = current ?: return null
        val max = config.camera.minFocusDistance
        if (max <= 0f) return null
        val clamped = diopters.coerceIn(0f, max)
        config.manualFocus = clamped
        config.focusRegion = null
        handler.post { reissueRepeating(config) }
        return clamped
    }

    /** Enables HDR (CONTROL_SCENE_MODE_HDR or the HAL's vendor key). Returns null when unsupported. */
    fun setHdr(enabled: Boolean): Boolean? {
        val config = current ?: return null
        if (config.camera.hdrMechanism == null) return null
        config.hdr = enabled
        handler.post { reissueRepeating(config) }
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
        val generation = ++sessionGeneration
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

        val preview = previewSurface?.takeIf { it.isValid }
        sessionPreviewSurface = preview
        val surfaces = buildList {
            preview?.let { add(it) }
            add(newReader.surface)
        }
        try {
            dev.createCaptureSession(surfaces, object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(newSession: CameraCaptureSession) {
                    if (released || generation != sessionGeneration) {
                        newSession.close()
                        return
                    }
                    session = newSession
                    // Build the request from the surfaces this session was configured with: the
                    // fields may already point at a newer reader/preview from a follow-up call.
                    val request = buildRepeatingRequest(
                        dev,
                        config,
                        target = newReader.surface,
                        preview = preview,
                    )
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
                    runCatching { failed.close() }
                    if (generation != sessionGeneration) return
                    if (surfaces.size > 1) {
                        // Preview + analysis may exceed the device's stream budget; retry alone.
                        Log.w(TAG, "session with preview failed, retrying without preview")
                        previewSurface = null
                        sessionPreviewSurface = null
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

    private fun buildRepeatingRequest(
        dev: CameraDevice,
        config: ActiveConfig,
        target: Surface? = reader?.surface,
        preview: Surface? = sessionPreviewSurface,
    ): CaptureRequest? {
        val targetSurface = target ?: return null
        return try {
            val template = if (config.jpegOnly) {
                CameraDevice.TEMPLATE_STILL_CAPTURE
            } else {
                CameraDevice.TEMPLATE_PREVIEW
            }
            val builder = dev.createCaptureRequest(template)
            builder.addTarget(targetSurface)
            preview?.takeIf { it.isValid }?.let { builder.addTarget(it) }
            builder.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
            // Preview does not need the zero-shutter-lag queue: with ZSL the HAL holds extra
            // frames, which shows up as ~100 ms of capture-to-app latency.
            if (android.os.Build.VERSION.SDK_INT >= 34) {
                builder.set(CaptureRequest.CONTROL_ENABLE_ZSL, false)
            }
            config.camera.aeRangeFor(config.fps)?.let {
                builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it)
            }
            // Exposure: manual ISO/shutter wins, otherwise the AE loop with compensation/lock.
            val iso = config.manualIso
            val shutter = config.manualShutterNs
            if (iso != null && shutter != null && config.camera.manualExposure) {
                builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                builder.set(CaptureRequest.SENSOR_SENSITIVITY, iso)
                builder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, shutter)
                builder.set(
                    CaptureRequest.SENSOR_FRAME_DURATION,
                    maxOf(shutter, 1_000_000_000L / config.fps.coerceAtLeast(1)),
                )
            } else {
                builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                if (config.camera.evRange != null) {
                    builder.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, config.evIndex)
                }
                builder.set(CaptureRequest.CONTROL_AE_LOCK, config.aeLock)
            }
            if (config.camera.hasFlash) {
                builder.set(
                    CaptureRequest.FLASH_MODE,
                    if (config.torch) CaptureRequest.FLASH_MODE_TORCH else CaptureRequest.FLASH_MODE_OFF,
                )
            }
            val manual = config.manualFocus
            val region = config.focusRegion
            config.aeRegion?.let { builder.set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(it)) }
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
                    val startedAt = SystemClock.elapsedRealtimeNanos()
                    val jpeg = if (config.jpegOnly) readJpeg(image) else imageToJpeg(image, config.rotation)
                    if (jpeg != null) {
                        val now = SystemClock.elapsedRealtimeNanos()
                        // Capture timestamp shares the elapsedRealtimeNanos clock on Android.
                        val ageMs = ((now - image.timestamp) / 1_000_000L).coerceAtLeast(0L)
                        val encodeMs = (now - startedAt) / 1_000_000L
                        lastFrameAgeMs = ageMs.toInt()
                        lastEncodeMs = encodeMs.toInt()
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
        if (config.meteringMode == MeteringMode.POINT) config.aeRegion = region
        // An explicit pick locks: freeze the lens as soon as AF settles (or after a timeout).
        config.focusLocked = false
        config.pendingLock = config.camera.autoFocus
        if (config.camera.autoFocus) {
            handler.postDelayed({
                if (config.pendingLock) lockFocusAtCurrentLens(config, lastLensDistance)
            }, FOCUS_LOCK_TIMEOUT_MS)
        }
        try {
            // Lock the repeating request onto the tapped region first, then fire a single scan.
            buildRepeatingRequest(dev, config)?.let { ses.setRepeatingRequest(it, focusTrace, handler) }
            val builder = dev.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
            builder.addTarget(target)
            sessionPreviewSurface?.takeIf { it.isValid }?.let { builder.addTarget(it) }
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
        const val HIGHLIGHT_REFRESH_MS = 2000L
        const val FOCUS_LOCK_TIMEOUT_MS = 2500L
        const val SUBJECT_WATCH_MS = 2000L
        const val SUBJECT_LUMA_SHIFT = 35f
    }
}
