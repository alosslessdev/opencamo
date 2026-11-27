package dev.opencamo.phone.camera

import android.content.Context
import android.graphics.ImageFormat
import android.graphics.Rect
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CameraManager
import android.util.Log
import android.util.Range
import android.util.Size
import kotlin.math.abs

/**
 * A camera this device can actually open and stream from.
 *
 * Unlike CameraX (which only sees `CameraManager.cameraIdList`), an id is accepted here as long as
 * the HAL resolves characteristics for it and `openCamera` succeeds — some OEMs ship extra rear
 * sensors that way. [sizes] are the YUV sizes the live pipeline can produce; [jpegSizes] are
 * JPEG-only sizes above them (empty when the HAL exposes none).
 */
data class CameraDescriptor(
    /** Protocol id: "back", "back2", ... "front", ... */
    val id: String,
    val label: String,
    /** Camera2 id handed to [CameraManager.openCamera]. */
    val camera2Id: String,
    val lensFacing: Int?,
    val sensorOrientation: Int,
    val activeArray: Rect,
    val sizes: List<Size>,
    val jpegSizes: List<Size>,
    val fpsRates: List<Int>,
    val aeFpsRanges: List<Range<Int>>,
    val zoomRange: Range<Float>?,
    val autoFocus: Boolean,
    /** "scene_mode" (standard CONTROL_SCENE_MODE_HDR), "vendor:<name>", or null when HDR is unavailable. */
    val hdrMechanism: String?,
    /** Diopters; 0 means fixed focus (no manual lens control). 1/metre. */
    val minFocusDistance: Float,
    /** True when the id is not part of `cameraIdList` (OEM-hidden rear sensor). */
    val hidden: Boolean,
) {
    val largestSize: Size
        get() = sizes.maxByOrNull { it.width * it.height }
            ?: throw IllegalStateException("camera $id has no supported sizes")

    /** Clamps a requested frame rate to the nearest supported rate (ties resolve to the lower rate). */
    fun clampFps(requested: Int): Int =
        fpsRates.minWithOrNull(compareBy<Int> { abs(it - requested) }.thenBy { it }) ?: requested

    /** The narrowest advertised AE range containing [fps], used as the hardware AE target. */
    fun aeRangeFor(fps: Int): Range<Int>? =
        aeFpsRanges
            .filter { fps >= it.lower && fps <= it.upper }
            .minByOrNull { it.upper - it.lower }

    /** Exact-size lookup; the stream never substitutes a different size. */
    fun size(width: Int, height: Int): Size? =
        sizes.firstOrNull { it.width == width && it.height == height }
}

/**
 * Enumerates cameras with plain Camera2 queries: the ids Android lists plus any extra ids the HAL
 * still resolves (their hardware is present, e.g. a second rear sensor behind the stock camera app).
 */
class CameraRepository(private val context: Context) {

    fun query(): List<CameraDescriptor> {
        val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val listed = cameraManager.cameraIdList.toSet()
        val ids = LinkedHashSet<String>(listed)

        // Probe past the listed ids: some devices expose extra (unlisted) sensors.
        var misses = 0
        var candidate = 0
        while (misses < PROBE_MISS_LIMIT && candidate < PROBE_ID_LIMIT) {
            val probeId = candidate.toString()
            if (probeId !in ids) {
                try {
                    cameraManager.getCameraCharacteristics(probeId)
                    ids += probeId
                    misses = 0
                } catch (e: Exception) {
                    misses++
                }
            }
            candidate++
        }

        val descriptors = mutableListOf<CameraDescriptor>()
        var backCount = 0
        var frontCount = 0
        var otherCount = 0

        for (camera2Id in ids.sortedBy { it.toIntOrNull() ?: Int.MAX_VALUE }) {
            val characteristics = try {
                cameraManager.getCameraCharacteristics(camera2Id)
            } catch (e: Exception) {
                continue
            }
            val facing = characteristics.get(CameraCharacteristics.LENS_FACING)
            val streamMap =
                characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: continue
            val sizes = streamMap.getOutputSizes(ImageFormat.YUV_420_888)
                ?.map { Size(it.width, it.height) }
                ?.distinct()
                ?: continue
            if (sizes.isEmpty()) continue

            // Above the YUV maximum the HAL may still expose JPEG-only sizes, including the
            // sensor's full-resolution mode (see android.hardware.camera2 getHighResolutionOutputSizes).
            val normalJpeg = streamMap.getOutputSizes(ImageFormat.JPEG)?.map { Size(it.width, it.height) }
                ?: emptyList()
            val highResJpeg = if (android.os.Build.VERSION.SDK_INT >= 29) {
                streamMap.getHighResolutionOutputSizes(ImageFormat.JPEG)?.map { Size(it.width, it.height) }
                    ?: emptyList()
            } else {
                emptyList()
            }
            // Android 13+: the sensor's full-resolution ("ultra high pixel"/remosaic) sizes live in
            // a separate maximum-resolution stream configuration map.
            val maxResMap = if (android.os.Build.VERSION.SDK_INT >= 33) {
                characteristics.get(
                    CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP_MAXIMUM_RESOLUTION,
                )
            } else {
                null
            }
            val maxResJpeg = maxResMap?.getOutputSizes(ImageFormat.JPEG)
                ?.map { Size(it.width, it.height) }
                ?.distinct()
                ?: emptyList()
            val maxResPixelArray = if (android.os.Build.VERSION.SDK_INT >= 33) {
                characteristics.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE_MAXIMUM_RESOLUTION)
            } else {
                null
            }
            fun sizesOf(map: android.hardware.camera2.params.StreamConfigurationMap?): String {
                if (map == null) return "null"
                fun s(format: Int) = map.getOutputSizes(format)?.joinToString(",") { "${it.width}x${it.height}" } ?: "-"
                return "yuv=" + s(ImageFormat.YUV_420_888) +
                    " jpeg=" + s(ImageFormat.JPEG) +
                    " priv=" + s(ImageFormat.PRIVATE) +
                    " raw=" + s(ImageFormat.RAW_SENSOR) +
                    " inJpeg=" + (map.getInputSizes(ImageFormat.JPEG)?.joinToString(",") ?: "-") +
                    " inYuv=" + (map.getInputSizes(ImageFormat.YUV_420_888)?.joinToString(",") ?: "-")
            }
            runCatching {
                val keys = characteristics.availableCaptureRequestKeys
                    .map { it.name }
                    .filter { it.contains("honor", true) || it.contains("sensor", true) || it.contains("res", true) }
                Log.i(TAG, "camera $camera2Id vendorKeys=" + keys.joinToString(","))
            }
            if (android.os.Build.VERSION.SDK_INT >= 33) {
                Log.i(TAG, "camera $camera2Id maxResMap " + sizesOf(maxResMap))
                characteristics.get(CameraCharacteristics.SCALER_MANDATORY_MAXIMUM_RESOLUTION_STREAM_COMBINATIONS)
                    ?.forEach { combo ->
                        val streams = combo.streamsInformation.joinToString(";") { sc ->
                            "in=${sc.isInput} uh=${sc.isUltraHighResolution} max=${sc.isMaximumSize} " +
                                "f=${sc.format} sizes=" +
                                sc.availableSizes.joinToString("|") { "${it.width}x${it.height}" }
                        }
                        Log.i(TAG, "camera $camera2Id maxResCombo $streams")
                    }
            }
            val jpegSizes = (normalJpeg + highResJpeg + maxResJpeg)
                .distinct()
                .filter { jpeg -> sizes.none { it == jpeg } }
                .sortedWith(compareByDescending<Size> { it.width * it.height })
            Log.i(
                TAG,
                "camera $camera2Id jpegOnly=" + jpegSizes.joinToString(",") { "${it.width}x${it.height}" } +
                    " highRes=" + highResJpeg.joinToString(",") { "${it.width}x${it.height}" } +
                    " maxResArray=" + maxResPixelArray +
                    " maxResJpeg=" + maxResJpeg.joinToString(",") { "${it.width}x${it.height}" },
            )

            val aeRanges = (
                characteristics.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
                    ?: arrayOf(Range(15, 30))
                ).toList()

            val baseId = when (facing) {
                CameraCharacteristics.LENS_FACING_BACK -> "back"
                CameraCharacteristics.LENS_FACING_FRONT -> "front"
                else -> "camera"
            }
            val index = when (baseId) {
                "back" -> ++backCount
                "front" -> ++frontCount
                else -> ++otherCount
            }
            val id = if (index == 1) baseId else "$baseId$index"
            val label = when (baseId) {
                "back" -> if (index == 1) "Back camera" else "Back camera $index"
                "front" -> if (index == 1) "Front camera" else "Front camera $index"
                else -> "Camera $camera2Id"
            }

            val activeArray = characteristics.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
                ?: Rect(0, 0, sizes.first().width, sizes.first().height)
            val afModes = characteristics.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)
                ?: intArrayOf()
            val minFocusDistance =
                characteristics.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
            val sceneModes = characteristics.get(CameraCharacteristics.CONTROL_AVAILABLE_SCENE_MODES)
                ?: intArrayOf()
            // Camera2 exposes HDR as CONTROL_SCENE_MODE_HDR; some HALs only offer a vendor request key.
            val vendorHdrKey = if (android.os.Build.VERSION.SDK_INT >= 28) {
                characteristics.availableCaptureRequestKeys
                    .firstOrNull { it.name.contains("HDRMode", ignoreCase = true) }
            } else {
                null
            }
            val hdrMechanism = when {
                sceneModes.contains(CameraMetadata.CONTROL_SCENE_MODE_HDR) -> "scene_mode"
                vendorHdrKey != null -> "vendor:${vendorHdrKey.name}"
                else -> null
            }
            Log.i(
                TAG,
                "camera $camera2Id sceneModes=" + sceneModes.joinToString(",") +
                    " hdr=" + hdrMechanism + " minFocus=" + minFocusDistance,
            )

            descriptors += CameraDescriptor(
                id = id,
                label = label,
                camera2Id = camera2Id,
                lensFacing = facing,
                sensorOrientation = characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION)
                    ?: 90,
                activeArray = activeArray,
                sizes = sizes.sortedWith(
                    compareByDescending<Size> { it.width * it.height }.thenBy { it.width }
                ),
                jpegSizes = jpegSizes,
                fpsRates = supportedFpsRates(aeRanges),
                aeFpsRanges = aeRanges,
                zoomRange = characteristics.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE),
                autoFocus = afModes.any {
                    it == CameraCharacteristics.CONTROL_AF_MODE_CONTINUOUS_PICTURE ||
                        it == CameraCharacteristics.CONTROL_AF_MODE_AUTO
                },
                hdrMechanism = hdrMechanism,
                minFocusDistance = minFocusDistance,
                hidden = camera2Id !in listed,
            )
            Log.i(
                TAG,
                "camera id=$camera2Id protocol=$id facing=$facing hidden=${camera2Id !in listed} " +
                    "sizes=${sizes.size} jpegOnly=${jpegSizes.size} zoom=${characteristics.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)}"
            )
        }

        // Back cameras first, then front, then anything else; each group by numeric id.
        val facingOrder = { id: Int? ->
            when (id) {
                CameraCharacteristics.LENS_FACING_BACK -> 0
                CameraCharacteristics.LENS_FACING_FRONT -> 1
                else -> 2
            }
        }
        return descriptors.sortedWith(
            compareBy<CameraDescriptor> { facingOrder(it.lensFacing) }
                .thenBy { it.camera2Id.toIntOrNull() ?: Int.MAX_VALUE }
        )
    }

    companion object {
        private const val TAG = "CameraRepository"
        private const val PROBE_MISS_LIMIT = 3
        private const val PROBE_ID_LIMIT = 16
        private val STANDARD_RATES = listOf(15, 20, 24, 30, 50, 60, 90, 120)

        /**
         * Derives the discrete frame rates the camera can deliver from its Camera2 AE target
         * FPS ranges: every standard rate that falls inside at least one advertised range.
         */
        fun supportedFpsRates(ranges: List<Range<Int>>): List<Int> {
            val rates = ranges
                .flatMap { range -> STANDARD_RATES.filter { it >= range.lower && it <= range.upper } }
                .distinct()
                .sorted()
            return rates.ifEmpty { listOf(ranges.maxOf { it.upper }) }
        }
    }
}
