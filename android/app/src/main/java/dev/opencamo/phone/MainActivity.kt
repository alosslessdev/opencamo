package dev.opencamo.phone

import android.Manifest
import android.content.Context
import android.content.pm.ActivityInfo
import android.content.res.ColorStateList
import android.content.pm.PackageManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.util.Size
import android.view.MotionEvent
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.WindowManager
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import dev.opencamo.phone.camera.CameraDescriptor
import dev.opencamo.phone.camera.CameraRepository
import dev.opencamo.phone.camera.FocusLockPolicy
import dev.opencamo.phone.camera.MeteringMode
import dev.opencamo.phone.camera.StreamController
import dev.opencamo.phone.server.MdnsAdvertiser
import dev.opencamo.phone.server.OpencamoServer
import dev.opencamo.phone.server.StreamConfig
import dev.opencamo.phone.ui.PreviewLayout
import dev.opencamo.phone.ui.FocusRingView
import java.io.IOException
import java.util.concurrent.Executors

/**
 * Single activity: live preview with tap-to-focus, camera/resolution/fps pickers that apply while
 * the server is running, focus and exposure controls, and live status.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var addressText: TextView
    private lateinit var cameraSpinner: Spinner
    private lateinit var resolutionSpinner: Spinner
    private lateinit var toggleButton: Button
    private lateinit var statusText: TextView
    private lateinit var previewContainer: PreviewLayout
    private lateinit var idlePanel: View
    private lateinit var previewView: SurfaceView
    private lateinit var focusRing: FocusRingView
    private lateinit var focusSeek: SeekBar
    private lateinit var focusDistanceText: TextView
    private lateinit var autoFocusButton: Button
    private lateinit var focusLockButton: Button
    private lateinit var exposureSeek: SeekBar
    private lateinit var exposureText: TextView
    private lateinit var exposureAutoButton: Button
    private lateinit var meteringSpinner: Spinner
    private lateinit var lockOrientation: CheckBox
    private lateinit var settingsPanel: View
    private lateinit var settingsButton: Button
    private lateinit var torchButton: Button

    /** Shown in the status area so a stale sideload is obvious at a glance. */
    private val buildLabel: String by lazy {
        runCatching {
            val info = packageManager.getPackageInfo(packageName, 0)
            "v${info.versionName} (${info.longVersionCode})"
        }.getOrDefault("v?")
    }

    private val repository by lazy { CameraRepository(this) }
    private val enumerationExecutor =
        Executors.newSingleThreadExecutor { r -> Thread(r, "opencamo-enumerate") }
    private val uiHandler = Handler(Looper.getMainLooper())
    private lateinit var displayManager: android.hardware.display.DisplayManager

    private var cameras: List<CameraDescriptor> = emptyList()
    private var resolutions: List<ResolutionChoice> = emptyList()
    private var bindingUi = false
    /** Last settings revision mirrored into the pickers; 0 matches a freshly created server. */
    private var settingsSeq = 0L
    private var lastDisplayRotation = -1
    private var previewBufferSize: Size? = null
    private var server: OpencamoServer? = null
    private var controller: StreamController? = null
    private val mdns by lazy { MdnsAdvertiser(this, Build.MODEL) }

    private var lastDelivered = 0L
    private var lastTickAt = 0L
    private var shownFps = 0

    private var evLower = 0
    private var evStep = 0f

    private data class ResolutionChoice(val size: Size, val jpegOnly: Boolean) {
        val label: String get() = "${size.width} x ${size.height}" + if (jpegOnly) " (JPEG)" else ""
    }

    private val cameraPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                startServer()
            } else {
                statusText.setText(R.string.camera_permission_denied)
            }
        }

    private val statusTicker = object : Runnable {
        override fun run() {
            val activeServer = server ?: return
            val now = SystemClock.elapsedRealtime()
            val delivered = activeServer.deliveredCount()
            val elapsed = now - lastTickAt
            if (elapsed > 0) {
                shownFps = ((delivered - lastDelivered) * 1000 / elapsed).toInt()
                lastDelivered = delivered
                lastTickAt = now
            }
            updateStatus()
            uiHandler.postDelayed(this, TICK_INTERVAL_MS)
        }
    }

    private val displayListener = object : android.hardware.display.DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = Unit
        override fun onDisplayRemoved(displayId: Int) = Unit
        override fun onDisplayChanged(displayId: Int) = onDisplayRotationChanged()
    }

    // ------------------------------------------------------------------------------- lifecycle

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        addressText = findViewById(R.id.text_address)
        cameraSpinner = findViewById(R.id.spinner_camera)
        resolutionSpinner = findViewById(R.id.spinner_resolution)
        toggleButton = findViewById(R.id.button_toggle)
        statusText = findViewById(R.id.text_status)
        previewContainer = findViewById(R.id.preview_container)
        idlePanel = findViewById(R.id.idle_panel)
        previewView = findViewById(R.id.preview_view)
        focusRing = findViewById(R.id.focus_ring)
        focusSeek = findViewById(R.id.seek_focus)
        focusDistanceText = findViewById(R.id.text_focus_distance)
        autoFocusButton = findViewById(R.id.button_autofocus)
        focusLockButton = findViewById(R.id.button_focus_lock)
        exposureSeek = findViewById(R.id.seek_exposure)
        exposureText = findViewById(R.id.text_exposure)
        exposureAutoButton = findViewById(R.id.button_exposure_auto)
        meteringSpinner = findViewById(R.id.spinner_metering)
        lockOrientation = findViewById(R.id.check_lock_orientation)
        settingsPanel = findViewById(R.id.settings_panel)
        settingsButton = findViewById(R.id.button_settings)
        torchButton = findViewById(R.id.button_torch)

        Log.i(TAG, "opencamo $buildLabel started")
        displayManager = getSystemService(Context.DISPLAY_SERVICE) as
            android.hardware.display.DisplayManager
        lastDisplayRotation = displayRotationDegrees()

        addressText.text = serverAddress()
        toggleButton.setOnClickListener { onToggleClicked() }
        settingsButton.setOnClickListener {
            val open = settingsPanel.visibility != View.VISIBLE
            settingsPanel.visibility = if (open) View.VISIBLE else View.GONE
            styleToggle(settingsButton, open)
        }
        lockOrientation.setOnCheckedChangeListener { _, checked ->
            requestedOrientation = if (checked) {
                // Pin the current orientation so the stream keeps its aspect until unlocked.
                when (displayRotationDegrees()) {
                    90, 270 -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                    else -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
                }
            } else {
                ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            }
        }
        wirePickers()
        wirePreview()
        wireFocusControls()
        wireExposureControls()

        // The camera list is refreshed in onResume() (also on the first launch).
    }

    override fun onResume() {
        super.onResume()
        displayManager.registerDisplayListener(displayListener, uiHandler)
        addressText.text = serverAddress()
        if (server == null) {
            refreshCameras()
        }
    }

    override fun onPause() {
        displayManager.unregisterDisplayListener(displayListener)
        super.onPause()
    }

    override fun onDestroy() {
        mdns.stop()
        uiHandler.removeCallbacks(statusTicker)
        stopServer()
        enumerationExecutor.shutdownNow()
        super.onDestroy()
    }

    // ---------------------------------------------------------------------------------- pickers

    private fun wirePickers() {
        cameraSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(
                parent: AdapterView<*>?,
                view: View?,
                position: Int,
                id: Long,
            ) {
                if (bindingUi) return
                cameras.getOrNull(position)?.let {
                    populateResolutionSpinners(it)
                    applyLiveConfig()
                }
            }

            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }
        val resolutionListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(
                parent: AdapterView<*>?,
                view: View?,
                position: Int,
                id: Long,
            ) {
                if (bindingUi) return
                val camera = selectedCamera() ?: return
                updatePreviewAspect(camera, resolutions.getOrNull(position)?.size)
                applyLiveConfig()
            }

            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }
        resolutionSpinner.onItemSelectedListener = resolutionListener
        meteringSpinner.adapter =
            spinnerAdapter(listOf("Point (focus point)", "Whole scene", "Highlights"))
        meteringSpinner.setSelection(0, false)
        meteringSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(
                parent: AdapterView<*>?,
                view: View?,
                position: Int,
                id: Long,
            ) {
                if (bindingUi) return
                val mode = when (position) {
                    1 -> MeteringMode.SCENE
                    2 -> MeteringMode.HIGHLIGHT
                    else -> MeteringMode.POINT
                }
                controller?.setMeteringMode(mode)
            }

            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }
    }

    /** Re-queries the camera list in the background and repopulates the pickers. */
    private fun refreshCameras() {
        val previous = cameras.getOrNull(cameraSpinner.selectedItemPosition)
        enumerationExecutor.execute {
            val found = try {
                repository.query()
            } catch (e: Exception) {
                Log.w(TAG, "Camera enumeration failed: ${e.message}")
                emptyList()
            }
            runOnUiThread {
                cameras = found
                if (found.isEmpty()) {
                    toggleButton.isEnabled = false
                    statusText.setText(R.string.no_cameras)
                    return@runOnUiThread
                }
                toggleButton.isEnabled = true
                populateCameraSpinner(previous)
                updateStatus()
            }
        }
    }

    private fun populateCameraSpinner(previous: CameraDescriptor?) {
        bindingUi = true
        cameraSpinner.adapter = spinnerAdapter(cameras.map { it.label })
        val index = if (previous != null) {
            cameras.indexOfFirst { it.id == previous.id }
        } else {
            cameras.indexOfFirst { it.id == "back" }
        }
        cameraSpinner.setSelection(if (index >= 0) index else 0)
        bindingUi = false
        cameras.getOrNull(if (index >= 0) index else 0)?.let { populateResolutionSpinners(it) }
    }

    private fun populateResolutionSpinners(camera: CameraDescriptor) {
        // Keep the user's resolution across rebuilds: the resolution is the primary choice and
        // nothing else (fps, list refresh) may silently change it.
        val previousSize = resolutions.getOrNull(resolutionSpinner.selectedItemPosition)?.size
        bindingUi = true
        resolutions = camera.sizes.map { ResolutionChoice(it, jpegOnly = false) } +
            camera.jpegSizes.map { ResolutionChoice(it, jpegOnly = true) }
        resolutionSpinner.adapter = spinnerAdapter(resolutions.map { it.label })
        if (previousSize != null) {
            val index = resolutions.indexOfFirst { it.size == previousSize }
            if (index >= 0) resolutionSpinner.setSelection(index)
        }
        bindingUi = false
        updatePreviewAspect(camera, resolutions.getOrNull(resolutionSpinner.selectedItemPosition)?.size)
    }

    private fun spinnerAdapter(items: List<String>): ArrayAdapter<String> =
        ArrayAdapter(this, android.R.layout.simple_spinner_item, items).apply {
            setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }

    // ---------------------------------------------------------------------------------- preview

    private fun wirePreview() {
        // SurfaceView + setFixedSize: the camera writes into exactly the size we ask for and
        // SurfaceFlinger scales the layer uniformly, so the preview can never be stretched.
        previewView.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                val camera = selectedCamera()
                val size = selectedResolution(camera ?: return)?.size
                if (camera != null && size != null) {
                    ensurePreviewSurface(camera, size, holder)
                } else {
                    holder.setSizeFromLayout()
                }
            }

            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) =
                Unit

            override fun surfaceDestroyed(holder: SurfaceHolder) {
                controller?.attachPreview(null)
            }
        })

        previewContainer.setOnTouchListener { view, event ->
            // Claim the gesture on DOWN, otherwise the ScrollView swallows it and UP never arrives.
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> true
                MotionEvent.ACTION_UP -> {
                    val active = controller
                    val camera = active?.activeCamera()
                    if (active == null || camera == null) {
                        statusText.setText(R.string.start_to_focus)
                        return@setOnTouchListener true
                    }
                    val bounds = previewContainer.imageBounds()
                    if (bounds.width() <= 0f || bounds.height() <= 0f ||
                        !bounds.contains(event.x, event.y)
                    ) {
                        return@setOnTouchListener true
                    }
                    val nx = ((event.x - bounds.left) / bounds.width()).coerceIn(0f, 1f).toDouble()
                    val ny = ((event.y - bounds.top) / bounds.height()).coerceIn(0f, 1f).toDouble()
                    active.focusAt(nx, ny)
                    focusRing.show(event.x, event.y)
                    statusText.text = buildString {
                        append("Focus/AE at ${"%.0f".format(nx * 100)}%, ${"%.0f".format(ny * 100)}%")
                        if (!camera.autoFocus) append(" (exposure only — this camera is fixed focus)")
                    }
                    focusSeek.progress = 0
                    focusDistanceText.setText(R.string.focus_distance_auto)
                    true
                }

                else -> true
            }
        }
    }

    /** Keeps the preview and the stream upright while the device is rotated. */
    private fun onDisplayRotationChanged() {
        val rotation = displayRotationDegrees()
        if (rotation == lastDisplayRotation) return
        lastDisplayRotation = rotation
        val camera = selectedCamera() ?: return
        updatePreviewAspect(camera, controller?.activeSize() ?: resolutions.firstOrNull()?.size)
        controller?.setDisplayRotation(rotation)
    }

    private fun displayRotationDegrees(): Int =
        when (@Suppress("DEPRECATION") display?.rotation ?: Surface.ROTATION_0) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }

    /**
     * The TextureView keeps the sensor aspect and is rotated as a view, so the image is never
     * stretched; the container itself is sized to the upright aspect.
     */
    private fun updatePreviewAspect(camera: CameraDescriptor, size: Size?) {
        val target = size ?: camera.largestSize
        val rotation = (camera.sensorOrientation - displayRotationDegrees() + 360) % 360
        val displayedWidth = if (rotation % 180 == 0) target.width else target.height
        val displayedHeight = if (rotation % 180 == 0) target.height else target.width
        // The buffer keeps the sensor aspect; rotation swaps it for display, so a 4:3 stream
        // becomes 3:4 in portrait exactly like a camera app.
        previewContainer.childRotation = rotation
        ensurePreviewSurface(camera, target, previewView.holder)
    }

    /**
     * Keeps the preview stream small (the view upscales it): a 12 MP analysis stream plus a
     * screen-sized preview exceeds this HAL's stream budget.
     */
    /** Supported preview size with the stream's aspect, small enough to share the HAL budget. */
    private fun previewBufferSizeFor(camera: CameraDescriptor, size: Size): Size {
        val targetAspect = size.width.toFloat() / size.height
        return camera.sizes
            .filter {
                kotlin.math.abs(it.width.toFloat() / it.height - targetAspect) < 0.01f &&
                    maxOf(it.width, it.height) <= PREVIEW_MAX_EDGE
            }
            .maxByOrNull { it.width * it.height }
            ?: camera.sizes
                .filter { maxOf(it.width, it.height) <= PREVIEW_MAX_EDGE }
                .maxByOrNull { it.width * it.height }
            ?: size
    }

    /**
     * Recreates the preview Surface when the required buffer size changes; the camera stream size
     * follows the surface, so this is what keeps the preview 1:1 with its buffer.
     */
    private fun ensurePreviewSurface(camera: CameraDescriptor, size: Size, holder: SurfaceHolder) {
        val desired = previewBufferSizeFor(camera, size)
        previewContainer.bufferWidth = desired.width
        previewContainer.bufferHeight = desired.height
        if (previewBufferSize != desired) {
            previewBufferSize = desired
            // The camera stream follows the surface size; the view only scales the layer.
            holder.setFixedSize(desired.width, desired.height)
        }
        controller?.attachPreview(holder.surface)
    }

    // ------------------------------------------------------------------------------ focus & expo

    private fun wireFocusControls() {
        focusSeek.max = FOCUS_SEEK_STEPS
        focusSeek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                val max = controller?.activeCamera()?.minFocusDistance ?: return
                if (max <= 0f) return
                val diopters = max * progress / FOCUS_SEEK_STEPS
                controller?.setFocusDistance(diopters)
                focusDistanceText.text = focusLabel(diopters)
            }

            override fun onStartTrackingTouch(bar: SeekBar) = Unit
            override fun onStopTrackingTouch(bar: SeekBar) = Unit
        })
        autoFocusButton.setOnClickListener {
            controller?.focusAuto()
            controller?.setFocusLockPolicy(FocusLockPolicy.IMPLICIT)
            focusSeek.progress = 0
            focusDistanceText.setText(R.string.focus_distance_auto)
            refreshToggleStates()
        }
        torchButton.setOnClickListener {
            val active = controller ?: return@setOnClickListener
            val on = !active.torchEnabled()
            active.setTorch(on)
            refreshToggleStates()
        }
        focusLockButton.setOnClickListener {
            val active = controller ?: return@setOnClickListener
            val lock = !active.focusLocked()
            active.setFocusLock(lock)
            if (lock) active.setFocusLockPolicy(FocusLockPolicy.ALWAYS)
            refreshToggleStates()
        }
        focusSeek.isEnabled = false
        autoFocusButton.isEnabled = false
        focusLockButton.isEnabled = false
    }

    private fun wireExposureControls() {
        exposureSeek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                val index = evLower + progress
                val applied = controller?.setExposureCompensation(index * evStep) ?: return
                exposureText.text = getString(R.string.exposure_value, applied)
            }

            override fun onStartTrackingTouch(bar: SeekBar) = Unit
            override fun onStopTrackingTouch(bar: SeekBar) = Unit
        })
        exposureAutoButton.setOnClickListener {
            controller?.exposureAuto()
            exposureSeek.progress = -evLower
            exposureText.setText(R.string.exposure_auto_label)
            refreshToggleStates()
        }
        exposureSeek.isEnabled = false
        exposureAutoButton.isEnabled = false
    }

    // --------------------------------------------------------------------------- server control

    private fun onToggleClicked() {
        if (server != null) {
            stopServer()
        } else {
            requestStart()
        }
    }

    private fun requestStart() {
        val granted = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        if (granted) {
            startServer()
        } else {
            cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    private fun startServer() {
        if (server != null) return
        val camera = selectedCamera()
        if (camera == null) {
            statusText.setText(R.string.no_cameras)
            return
        }
        val choice = selectedResolution(camera) ?: ResolutionChoice(camera.largestSize, false)
        val fps = selectedFps(camera)

        // The camera session is owned by this activity, so the device must not suspend while
        // streaming: hold the screen on for as long as the server runs.
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val newController = StreamController(this, displayRotationDegrees())
        val newServer = OpencamoServer(
            port = OpencamoServer.DEFAULT_PORT,
            cameraRepository = repository,
            streamController = newController,
            deviceName = Build.MODEL,
            // Seed the shared settings with what the pickers already show, so the first
            // /v1/settings read agrees with this screen instead of overriding it.
            initialSettings = StreamConfig(camera, choice.size, fps),
            onClientsChanged = { runOnUiThread { updateStatus() } },
        )
        try {
            newServer.start()
        } catch (e: IOException) {
            Log.e(TAG, "Server failed to start: ${e.message}")
            statusText.text =
                "Failed to start server on port ${OpencamoServer.DEFAULT_PORT}: ${e.message}"
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            newController.release()
            return
        }

        server = newServer
        controller = newController
        mdns.start(OpencamoServer.DEFAULT_PORT)
        ensurePreviewSurface(camera, choice.size, previewView.holder)
        newController.configure(camera, choice.size, fps)
        updatePreviewAspect(camera, choice.size)

        // Settings stay live: changing them restarts the camera session in place.
        previewContainer.visibility = View.VISIBLE
        idlePanel.visibility = View.GONE
        settingsPanel.visibility = View.GONE
        toggleButton.setText(R.string.stop_camera)
        refreshToggleStates()
        focusSeek.isEnabled = camera.minFocusDistance > 0f
        autoFocusButton.isEnabled = camera.autoFocus
        focusLockButton.isEnabled = camera.autoFocus
        focusDistanceText.setText(R.string.focus_distance_auto)

        val evRange = camera.evRange
        val exposureSupported = evRange != null && camera.evStep > 0f
        exposureSeek.isEnabled = exposureSupported
        exposureAutoButton.isEnabled = exposureSupported
        if (evRange != null) {
            evLower = evRange.lower
            evStep = camera.evStep
            exposureSeek.max = (evRange.upper - evRange.lower).coerceAtLeast(0)
            exposureSeek.progress = -evRange.lower
        }
        exposureText.setText(R.string.exposure_auto_label)

        lastDelivered = 0L
        lastTickAt = SystemClock.elapsedRealtime()
        shownFps = 0
        uiHandler.removeCallbacks(statusTicker)
        uiHandler.postDelayed(statusTicker, TICK_INTERVAL_MS)
        updateStatus()
    }

    private fun stopServer() {
        uiHandler.removeCallbacks(statusTicker)
        mdns.stop()
        server?.stop()
        server = null
        // The next server starts a fresh settings revision from the pickers.
        settingsSeq = 0L
        controller?.release()
        controller = null
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        focusSeek.isEnabled = false
        autoFocusButton.isEnabled = false
        focusLockButton.isEnabled = false
        exposureSeek.isEnabled = false
        exposureAutoButton.isEnabled = false
        focusDistanceText.setText(R.string.focus_distance_auto)
        exposureText.setText(R.string.exposure_auto_label)
        focusLockButton.setText(R.string.lock_focus)
        previewContainer.visibility = View.GONE
        idlePanel.visibility = View.VISIBLE
        settingsPanel.visibility = View.GONE
        toggleButton.setText(R.string.start_camera)
        shownFps = 0
        updateStatus()
    }

    /** Pushes the current picker state into the running session (no stop/start needed). */
    private fun applyLiveConfig() {
        val activeServer = server ?: return
        val camera = selectedCamera() ?: return
        val choice = selectedResolution(camera) ?: return
        val fps = selectedFps(camera)
        updatePreviewAspect(camera, choice.size)
        activeServer.reconfigure(camera, choice.size, fps)
        lastDelivered = activeServer.deliveredCount()
        lastTickAt = SystemClock.elapsedRealtime()
        updateStatus()
    }

    /** Tints a bar button so its on/off state is visible at a glance. */
    private fun styleToggle(button: Button, active: Boolean) {
        button.backgroundTintList = ColorStateList.valueOf(
            if (active) TOGGLE_ON_COLOR else TOGGLE_OFF_COLOR,
        )
    }

    private fun refreshToggleStates() {
        val active = controller
        val locked = active?.focusLocked() ?: false
        val manualFocus = active?.manualFocus() != null
        styleToggle(focusLockButton, locked)
        focusLockButton.setText(if (locked) R.string.unlock_focus else R.string.lock_focus)
        styleToggle(autoFocusButton, active != null && !locked && !manualFocus)
        styleToggle(torchButton, active?.torchEnabled() == true)
        styleToggle(settingsButton, settingsPanel.visibility == View.VISIBLE)
        val exposure = active?.exposureState()
        val manualExposure = exposure?.get("manual") == true
        val aeLocked = exposure?.get("lock") == true
        styleToggle(exposureAutoButton, active != null && !manualExposure && !aeLocked)
    }

    /**
     * Mirrors the shared settings into the pickers when another source (the desktop client)
     * changed them, so both screens always show the same state.
     *
     * A state is adopted only when its revision is newer than the one already shown, and
     * adopting never writes back — that is what keeps the two UIs from overriding each other.
     * Every setter here runs inside a single `bindingUi` scope, so the picker listeners cannot
     * re-enter `applyLiveConfig()` and echo the very settings we just received.
     */
    private fun syncPickersToSettings() {
        val state = server?.settings() ?: return
        if (state.seq == settingsSeq) return

        val cameraIndex = cameras.indexOfFirst { it.id == state.cameraId }
        if (cameraIndex < 0) return // camera list not loaded yet; the next tick retries
        val camera = cameras[cameraIndex]
        val cameraChanged = cameraSpinner.selectedItemPosition != cameraIndex
        // The resolution list only ever changes with the camera.
        val list = if (cameraChanged) {
            camera.sizes.map { ResolutionChoice(it, jpegOnly = false) } +
                camera.jpegSizes.map { ResolutionChoice(it, jpegOnly = true) }
        } else {
            resolutions
        }
        val sizeIndex = list.indexOfFirst {
            it.size.width == state.width && it.size.height == state.height
        }
        // The revision is only recorded once the state is really on screen, so a half-ready
        // picker retries instead of silently keeping a selection the phone does not have.
        if (sizeIndex < 0) return

        bindingUi = true
        if (cameraChanged) {
            cameraSpinner.setSelection(cameraIndex)
            resolutions = list
            resolutionSpinner.adapter = spinnerAdapter(list.map { it.label })
        }
        if (resolutionSpinner.selectedItemPosition != sizeIndex) {
            resolutionSpinner.setSelection(sizeIndex)
        }
        bindingUi = false
        settingsSeq = state.seq

        updatePreviewAspect(camera, resolutions.getOrNull(resolutionSpinner.selectedItemPosition)?.size)
    }

    private fun updateStatus() {
        val activeServer = server
        if (activeServer == null) {
            statusText.text = "opencamo $buildLabel\n" + getString(R.string.status_stopped)
            return
        }
        syncPickersToSettings()
        val active = controller
        val camera = active?.activeCamera()
        val size = active?.activeSize()
        val fps = active?.activeFps()
        val measured = if (camera != null && size != null) active.measuredFps(size) else null
        val config = if (camera != null && size != null) {
            "${camera.label} - ${size.width} x ${size.height} @ $fps fps" +
                (measured?.let { " (measured ${"%.1f".format(it)} fps)" } ?: "")
        } else {
            "waiting for first client"
        }
        statusText.text = "opencamo $buildLabel\n" +
            "Server running on port ${OpencamoServer.DEFAULT_PORT}\n" +
            "Clients connected: ${activeServer.clientCount()}\n" +
            "Delivered: $shownFps fps\n" +
            "Active: $config"
        refreshToggleStates()
    }

    private fun focusLabel(diopters: Float): String {
        if (diopters <= 0f) return getString(R.string.focus_distance_infinity)
        val meters = 1f / diopters
        val metersText = if (meters >= 10f) "\u221e" else "%.2f m".format(meters)
        return getString(R.string.focus_distance_value, diopters, metersText)
    }

    private fun selectedCamera(): CameraDescriptor? =
        cameras.getOrNull(cameraSpinner.selectedItemPosition)

    private fun selectedResolution(camera: CameraDescriptor): ResolutionChoice? =
        resolutions.getOrNull(resolutionSpinner.selectedItemPosition)
            ?: camera.sizes.firstOrNull()?.let { ResolutionChoice(it, false) }

    /** The app always streams at the camera's maximum supported rate. */
    private fun selectedFps(camera: CameraDescriptor): Int =
        camera.fpsRates.maxOrNull() ?: DEFAULT_FPS

    /** All usable addresses, one per line ("http://ip:47777 (Wi-Fi)"); both transports are live. */
    private fun serverAddress(): String {
        val addresses = deviceAddresses()
        return if (addresses.isEmpty()) {
            "http://${deviceIpAddress()}:${OpencamoServer.DEFAULT_PORT}"
        } else {
            addresses.joinToString("\n")
        }
    }

    /** Every address a client can use, labelled by transport (there is no mode to switch). */
    private fun deviceAddresses(): List<String> {
        val labelled = mutableListOf<Pair<Int, String>>()
        runCatching {
            java.net.NetworkInterface.getNetworkInterfaces().toList().forEach { nic ->
                if (!nic.isUp || nic.isLoopback) return@forEach
                val label = when {
                    nic.name.startsWith("wlan") -> "Wi-Fi"
                    nic.name.startsWith("usb") || nic.name.startsWith("rndis") -> "USB"
                    nic.name.startsWith("eth") || nic.name.startsWith("enp") -> "Ethernet"
                    else -> null
                } ?: return@forEach
                val rank = when (label) {
                    "Wi-Fi" -> 0
                    "USB" -> 1
                    else -> 2
                }
                nic.inetAddresses.toList().forEach { address ->
                    val ip = address as? java.net.Inet4Address ?: return@forEach
                    if (ip.isLoopbackAddress || ip.isLinkLocalAddress) return@forEach
                    labelled += rank to "http://${ip.hostAddress}:${OpencamoServer.DEFAULT_PORT}  ($label)"
                }
            }
        }
        return labelled.sortedBy { it.first }.map { it.second }.distinct()
    }

    /**
     * Address clients can use: the Wi-Fi address when connected, otherwise the USB-tethering
     * interface (so USB mode shows something usable instead of "Wi-Fi not connected").
     */
    private fun deviceIpAddress(): String {
        val candidates = mutableListOf<String>()
        runCatching {
            java.net.NetworkInterface.getNetworkInterfaces().toList().forEach { nic ->
                if (!nic.isUp || nic.isLoopback) return@forEach
                nic.inetAddresses.toList().forEach { address ->
                    val ip = address as? java.net.Inet4Address ?: return@forEach
                    if (ip.isLoopbackAddress || ip.isLinkLocalAddress) return@forEach
                    val name = nic.name
                    // Prefer Wi-Fi, then USB tethering, then anything else.
                    val rank = when {
                        name.startsWith("wlan") -> 0
                        name.startsWith("usb") || name.startsWith("rndis") -> 1
                        else -> 2
                    }
                    candidates += "$rank ${ip.hostAddress}"
                }
            }
        }
        val best = candidates.minByOrNull { it.substringBefore(' ') }
        if (best != null) return best.substringAfter(' ')
        return "Wi-Fi not connected"
    }

    companion object {
        private const val TAG = "MainActivity"
        private const val DEFAULT_FPS = 30
        private const val TICK_INTERVAL_MS = 1000L
        private const val FOCUS_SEEK_STEPS = 1000
        private const val PREVIEW_MAX_EDGE = 1280
        private const val TOGGLE_ON_COLOR = 0xFF2E7D32.toInt()
        private const val TOGGLE_OFF_COLOR = 0x33FFFFFF.toInt()
    }
}
