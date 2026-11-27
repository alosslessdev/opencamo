package dev.opencamo.phone.camera

import android.app.Activity
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.hardware.camera2.CaptureRequest
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.util.Size
import android.view.Surface
import androidx.camera.camera2.interop.Camera2CameraControl
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.CaptureRequestOptions
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import java.io.ByteArrayOutputStream
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.math.abs
import kotlin.concurrent.withLock

/**
 * Single-slot frame channel: [publish] overwrites the previous frame unconditionally and
 * wakes every reader (latest-frame-wins, frames are dropped, never queued). Readers that
 * cannot keep up simply miss frames because they always receive the newest slot contents.
 */
class FrameHub {

    /** A published frame and the monotonic sequence number it was published at. */
    class Frame(val data: ByteArray, val sequence: Long)

    private val lock = ReentrantLock()
    private val frameAvailable = lock.newCondition()
    private var latest: Frame? = null
    private var published = 0L
    private var epoch = 0L

    /** Sequence number of the most recent publish, used to skip frames older than a session. */
    val sequence: Long
        get() = lock.withLock { published }

    /**
     * Starts a new configuration epoch: frames analysed for an older binding are dropped from now
     * on, so a client that just switched resolution never receives a frame from the old one.
     */
    fun beginEpoch(newEpoch: Long) {
        lock.withLock {
            epoch = newEpoch
            latest = null
        }
    }

    fun publish(frame: ByteArray, frameEpoch: Long) {
        lock.withLock {
            if (frameEpoch != epoch) return
            latest = Frame(frame, ++published)
            frameAvailable.signalAll()
        }
    }

    /**
     * Waits for the newest frame published after [afterSequence] and returns it, or null when the
     * thread is interrupted. A cleared hub (e.g. during a camera rebind) simply keeps waiting, so a
     * reconfigure never ends a session that has not received its first frame yet.
     */
    fun awaitNext(afterSequence: Long): Frame? = lock.withLock {
        try {
            while (!Thread.currentThread().isInterrupted &&
                (latest?.sequence ?: 0L) <= afterSequence
            ) {
                frameAvailable.await(WAIT_POLL_MS, TimeUnit.MILLISECONDS)
            }
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            return null
        }
        if (Thread.currentThread().isInterrupted) null else latest
    }

    /** Drops the current frame, e.g. when the camera is reconfigured. */
    fun clear() {
        lock.withLock { latest = null }
    }

    private companion object {
        const val WAIT_POLL_MS = 250L
    }
}

/**
 * Owns the CameraX pipeline. Binds a single [ImageAnalysis] use case at the active stream
 * configuration and publishes JPEG-encoded frames into [hub]. Reconfiguration is serialized
 * on a dedicated bind thread.
 */
class StreamController(
    context: Context,
    private val lifecycleOwner: LifecycleOwner,
) {
    val hub = FrameHub()
    private val epochCounter = AtomicLong()

    private val appContext = context.applicationContext
    private val displayRotation: Int =
        (context as? Activity)?.windowManager?.defaultDisplay?.rotation ?: Surface.ROTATION_0
    private val analyzerExecutor: ExecutorService =
        Executors.newSingleThreadExecutor { r -> Thread(r, "opencamo-analyzer") }
    private val mainHandler = Handler(Looper.getMainLooper())

    private var provider: ProcessCameraProvider? = null
    private var released = false

    /**
     * (Re)binds the camera for the given configuration. Returns immediately; the bind itself runs
     * on the main thread because [ProcessCameraProvider] requires it.
     */
    fun configure(camera: CameraDescriptor, size: Size, fps: Int) {
        // Invalidate frames from the previous configuration before the rebind is even posted, so
        // no stale-resolution frame can reach a client that already asked for the new one.
        val epoch = epochCounter.incrementAndGet()
        hub.beginEpoch(epoch)
        mainHandler.post {
            if (!released) doConfigure(camera, size, fps, epoch)
        }
    }

    /** Unbinds the camera and releases the camera provider. The controller is unusable afterwards. */
    fun release() {
        mainHandler.post {
            released = true
            provider?.unbindAll()
            hub.clear()
            analyzerExecutor.shutdown()
        }
    }

    @OptIn(ExperimentalCamera2Interop::class)
    private fun doConfigure(camera: CameraDescriptor, size: Size, fps: Int, epoch: Long) {
        val ready = provider
        if (ready != null) {
            bind(ready, camera, size, fps, epoch)
            return
        }
        val future = ProcessCameraProvider.getInstance(appContext)
        future.addListener({
            try {
                provider = future.get()
                if (!released) bind(provider!!, camera, size, fps, epoch)
            } catch (e: Exception) {
                Log.e(TAG, "Camera provider unavailable", e)
            }
        }, ContextCompat.getMainExecutor(appContext))
    }

    @OptIn(ExperimentalCamera2Interop::class)
    private fun bind(
        cameraProvider: ProcessCameraProvider,
        camera: CameraDescriptor,
        size: Size,
        fps: Int,
        epoch: Long,
    ) {
        try {
            cameraProvider.unbindAll()

            // CameraX filters candidates by an aspect ratio before applying the resolution
            // strategy, so the ratio has to match the request or a 16:9 ask silently becomes
            // the nearest 4:3 size (e.g. 1280x720 -> 1280x960).
            val resolutionSelector = ResolutionSelector.Builder()
                .setAspectRatioStrategy(aspectRatioStrategyFor(size))
                .setResolutionStrategy(
                    ResolutionStrategy(
                        size,
                        ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER,
                    )
                )
                .build()
            val imageAnalysis = ImageAnalysis.Builder()
                .setResolutionSelector(resolutionSelector)
                // CameraX drops frames at the source as well; combined with FrameHub this
                // keeps end-to-end latency bounded (latest-frame-wins, never queued).
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .setTargetRotation(displayRotation)
                .build()
            imageAnalysis.setAnalyzer(analyzerExecutor) { proxy -> analyze(proxy, epoch) }

            val selector = CameraSelector.Builder()
                .addCameraFilter { cameras ->
                    cameras.filter { Camera2CameraInfo.from(it).cameraId == camera.camera2Id }
                }
                .build()
            val bound = cameraProvider.bindToLifecycle(lifecycleOwner, selector, imageAnalysis)
            applyAeTargetFps(bound, camera, fps)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to bind camera ${camera.id} at ${size.width}x${size.height}", e)
        }
    }

    /** Picks the CameraX-supported aspect ratio (4:3 or 16:9) closest to the requested size. */
    private fun aspectRatioStrategyFor(size: Size): AspectRatioStrategy {
        val ratio = size.width.toDouble() / size.height
        return if (abs(ratio - RATIO_16_9) < abs(ratio - RATIO_4_3)) {
            AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY
        } else {
            AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY
        }
    }

    private fun analyze(imageProxy: ImageProxy, epoch: Long) {
        try {
            val frame = encodeJpeg(imageProxy)
            if (frame != null) {
                hub.publish(frame, epoch)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Frame dropped: ${e.message}")
        } finally {
            imageProxy.close()
        }
    }

    /** YUV -> Bitmap (CameraX libyuv conversion), upright rotation, then JPEG at ~quality 80. */
    private fun encodeJpeg(imageProxy: ImageProxy): ByteArray? {
        val degrees = imageProxy.imageInfo.rotationDegrees
        val raw = imageProxy.toBitmap()
        val upright = if (degrees == 0 || raw.width == 0 || raw.height == 0) {
            raw
        } else {
            val matrix = Matrix().apply { postRotate(degrees.toFloat()) }
            Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, matrix, true)
        }
        val output = ByteArrayOutputStream()
        upright.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, output)
        if (upright !== raw) upright.recycle()
        raw.recycle()
        return output.toByteArray()
    }

    @OptIn(ExperimentalCamera2Interop::class)
    private fun applyAeTargetFps(camera: Camera, descriptor: CameraDescriptor, fps: Int) {
        val range = descriptor.aeRangeFor(fps) ?: return
        val options = CaptureRequestOptions.Builder()
            .setCaptureRequestOption(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, range)
            .build()
        Camera2CameraControl.from(camera.cameraControl).setCaptureRequestOptions(options)
    }

    private companion object {
        const val TAG = "StreamController"
        const val JPEG_QUALITY = 80
        const val RATIO_4_3 = 4.0 / 3.0
        const val RATIO_16_9 = 16.0 / 9.0
    }
}
