package dev.opencamo.phone.server

import android.util.Log
import android.util.Size
import dev.opencamo.phone.camera.CameraDescriptor
import dev.opencamo.phone.camera.CameraRepository
import dev.opencamo.phone.camera.StreamController
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong

/** A resolved /v1/stream configuration. Two sessions with the same [key] share one stream. */
data class StreamConfig(
    val camera: CameraDescriptor,
    val size: Size,
    val fps: Int,
) {
    val key: String get() = "${camera.id}:${size.width}x${size.height}:$fps"
}

/**
 * Minimal HTTP/1.1 server implementing the opencamo wire protocol:
 *
 *  - `GET /v1/capabilities` – cameras, exact resolutions, measured frame rates, zoom/focus support
 *  - `GET /v1/stream?camera&width&height&fps` – multipart MJPEG, boundary `frame`
 *  - `GET /v1/snapshot?camera&width&height&fps&grid&max` – single JPEG (optional coordinate grid)
 *  - `GET /v1/focus?x&y` – tap-to-focus at normalized coordinates of the streamed image
 *  - `GET /v1/focus/auto` – back to continuous auto focus
 *  - `GET /v1/zoom?ratio=` – sensor zoom / lens switch (e.g. 0.6 for the ultra-wide)
 *  - `GET /v1/stats` – active configuration, measured fps, clients
 *  - `GET /v1/ping` – `pong`
 *
 * Only one camera configuration is active at a time: a request with a new camera/width/height/fps
 * reconfigured the single camera session. Clients that request the same configuration share it;
 * every session writer reads only the latest frame (drop, never queue).
 */
class OpencamoServer(
    private val port: Int,
    private val cameraRepository: CameraRepository,
    private val streamController: StreamController,
    private val deviceName: String,
    private val onClientsChanged: (Int) -> Unit,
) {
    private val streamSessions = CopyOnWriteArrayList<StreamSession>()
    private val deliveredFrames = AtomicLong(0)
    private val streamLock = Any()

    @Volatile
    private var currentConfig: StreamConfig? = null

    @Volatile
    private var running = false

    private var serverSocket: ServerSocket? = null

    private class StreamSession(val socket: Socket, val config: StreamConfig, val thread: Thread)

    @Throws(IOException::class)
    fun start() {
        check(!running) { "server already started" }
        val socket = ServerSocket(port)
        serverSocket = socket
        running = true
        Thread({
            while (running) {
                try {
                    val client = socket.accept()
                    Thread({ handleConnection(client) }, "opencamo-conn").start()
                } catch (e: IOException) {
                    if (running) Log.w(TAG, "Accept failed: ${e.message}")
                }
            }
        }, "opencamo-accept").start()
    }

    fun stop() {
        if (!running) return
        running = false
        try {
            serverSocket?.close()
        } catch (e: IOException) {
            Log.w(TAG, "Error closing server socket: ${e.message}")
        }
        serverSocket = null
        closeAllStreamSessions()
        currentConfig = null
        onClientsChanged(0)
    }

    /** Applies a settings change made on the phone: restarts the camera and stream sessions. */
    fun reconfigure(camera: CameraDescriptor, size: Size, fps: Int) {
        val requested = StreamConfig(camera, size, fps)
        // Spurious UI refreshes must not kill a running stream.
        if (currentConfig?.key == requested.key &&
            streamController.activeCamera()?.camera2Id == camera.camera2Id
        ) {
            return
        }
        synchronized(streamLock) {
            closeAllStreamSessions()
            currentConfig = StreamConfig(camera, size, fps)
        }
        streamController.configure(camera, size, fps)
        onClientsChanged(0)
    }

    fun clientCount(): Int = streamSessions.size

    fun deliveredCount(): Long = deliveredFrames.get()

    fun currentConfig(): StreamConfig? = currentConfig

    // --------------------------------------------------------------------- request handling

    private fun handleConnection(socket: Socket) {
        try {
            socket.tcpNoDelay = true
            val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
            val output = socket.getOutputStream()
            processRequest(socket, reader, output)
        } catch (e: IOException) {
            // Client went away mid-request; nothing to clean up beyond the finally block.
        } finally {
            try {
                socket.close()
            } catch (e: IOException) {
                // Already closed.
            }
        }
    }

    private fun processRequest(socket: Socket, reader: BufferedReader, output: OutputStream) {
        val requestLine = reader.readLine() ?: return
        var headerLines = 0
        while (true) {
            val line = reader.readLine() ?: break
            if (line.isEmpty()) break
            if (++headerLines > MAX_HEADER_LINES) {
                sendError(output, 400, "too many headers")
                return
            }
        }

        val requestParts = requestLine.split(' ')
        if (requestParts.size < 3) {
            sendError(output, 400, "malformed request line")
            return
        }
        if (requestParts[0] != "GET") {
            sendError(output, 405, "method not allowed")
            return
        }

        val (path, query) = splitTarget(requestParts[1])
        try {
            when (path) {
                PATH_CAPABILITIES -> sendJson(output, STATUS_OK, buildCapabilities())
                PATH_PING -> sendPong(output)
                PATH_STREAM -> handleStream(socket, output, parseQuery(query))
                PATH_CONFIG -> handleConfig(output, parseQuery(query))
                PATH_SNAPSHOT -> handleSnapshot(output, parseQuery(query))
                PATH_FOCUS -> handleFocus(output, parseQuery(query))
                PATH_FOCUS_AUTO -> handleFocusAuto(output, parseQuery(query))
                PATH_ZOOM -> handleZoom(output, parseQuery(query))
                PATH_HDR -> handleHdr(output, parseQuery(query))
                PATH_TORCH -> handleTorch(output, parseQuery(query))
                PATH_EXPOSURE -> handleExposure(output, parseQuery(query))
                PATH_EXPOSURE_AUTO -> handleExposureAuto(output, parseQuery(query))
                PATH_METERING -> handleMetering(output, parseQuery(query))
                PATH_STATS -> sendJson(output, STATUS_OK, buildStats())
                else -> sendError(output, 404, "not found")
            }
        } catch (e: IOException) {
            throw e // client went away mid-response
        } catch (e: Exception) {
            // Never leave the client hanging: e.g. CameraAccessException during enumeration.
            Log.e(TAG, "Request failed: ${e.message}")
            try {
                sendError(output, 500, "internal error")
            } catch (ignored: IOException) {
                // Client already gone.
            }
        }
    }

    // --------------------------------------------------------------------------- capabilities

    private fun buildCapabilities(): String {
        // Fresh query per request so hot-plugged/switched cameras appear (protocol rule).
        val cameras = cameraRepository.query()
        val camerasJson = JSONArray()
        for (camera in cameras) {
            val resolutions = JSONArray()
            for (size in camera.sizes) {
                resolutions.put(
                    resolutionJson(camera, size, "yuv")
                )
            }
            for (size in camera.jpegSizes) {
                resolutions.put(
                    resolutionJson(camera, size, "jpeg")
                )
            }
            val json = JSONObject()
                .put("id", camera.id)
                .put("label", camera.label)
                .put("resolutions", resolutions)
                .put(
                    "facing",
                    when (camera.lensFacing) {
                        android.hardware.camera2.CameraCharacteristics.LENS_FACING_BACK -> "back"
                        android.hardware.camera2.CameraCharacteristics.LENS_FACING_FRONT -> "front"
                        else -> "external"
                    },
                )
                .put("sensor_orientation", camera.sensorOrientation)
                .put("hidden", camera.hidden)
                .put("auto_focus", camera.autoFocus)
                .put("hdr", camera.hdrMechanism != null)
                .put("flash", camera.hasFlash)
                .put(
                    "focus",
                    JSONObject()
                        .put("tap", camera.autoFocus)
                        .put("auto", camera.autoFocus)
                        .put("manual", camera.minFocusDistance > 0f)
                        .put("max_distance", camera.minFocusDistance)
                        .put("lock", true)
                        .put("lock_policy", "implicit"),
                )
                .put(
                    "exposure",
                    JSONObject()
                        .put("ev_min", (camera.evRange?.lower ?: 0) * camera.evStep)
                        .put("ev_max", (camera.evRange?.upper ?: 0) * camera.evStep)
                        .put("ev_step", camera.evStep)
                        .put("lock", true)
                        .put("manual", camera.manualExposure)
                        .put(
                            "iso",
                            camera.isoRange?.let { JSONArray().put(it.lower).put(it.upper) }
                                ?: JSONObject.NULL,
                        )
                        .put(
                            "shutter_ns",
                            camera.shutterRange?.let { JSONArray().put(it.lower).put(it.upper) }
                                ?: JSONObject.NULL,
                        ),
                )
            camera.zoomRange?.let {
                json.put("zoom", JSONObject().put("min", it.lower).put("max", it.upper))
            }
            camerasJson.put(json)
        }
        return JSONObject()
            .put("protocol", PROTOCOL_VERSION)
            .put("app", APP_ID)
            .put("version", APP_VERSION)
            .put("device_name", deviceName)
            .put(
                "features",
                JSONObject()
                    .put("snapshot", true)
                    .put("grid", true)
                    .put("focus", true)
                    .put("zoom", true)
                    .put("measured_fps", true)
                    .put("metering", JSONArray().put("point").put("scene").put("highlight")),
            )
            .put("cameras", camerasJson)
            .toString()
    }

    private fun resolutionJson(camera: CameraDescriptor, size: Size, path: String): JSONObject {
        val json = JSONObject()
            .put("width", size.width)
            .put("height", size.height)
            .put("fps", JSONArray(camera.fpsRates))
            .put("path", path)
        streamController.measuredFps(camera, size)?.let { json.put("measured_fps", round1(it)) }
        return json
    }

    private fun buildStats(): String {
        val json = JSONObject()
            .put("clients", clientCount())
            .put("delivered", deliveredCount())
            .put("zoom", round1(streamController.activeZoom().toDouble()))
            .put("hdr", streamController.hdrEnabled())
            .put("torch", streamController.torchEnabled())
            .put(
                "latency",
                JSONObject()
                    .put("frame_age_ms", streamController.lastFrameAgeMs)
                    .put("encode_ms", streamController.lastEncodeMs),
            )
            .put("exposure", JSONObject(streamController.exposureState()))
            .put(
                "focus",
                JSONObject()
                    .put("locked", streamController.focusLocked())
                    .put(
                        "policy",
                        streamController.focusLockPolicy()?.name?.lowercase() ?: "implicit",
                    )
                    .put("distance", streamController.manualFocus() ?: JSONObject.NULL),
            )
        // The camera may be armed by /v1/config or a snapshot, not only by a stream client.
        val camera = streamController.activeCamera()
        val size = streamController.activeSize()
        if (camera != null && size != null) {
            val active = JSONObject()
                .put("camera", camera.id)
                .put("width", size.width)
                .put("height", size.height)
                .put("fps", streamController.activeFps() ?: 0)
                .put("streaming", clientCount() > 0)
            streamController.measuredFps(camera, size)?.let {
                active.put("measured_fps", round1(it))
            }
            json.put("active", active)
        }
        streamController.lastError?.let { json.put("error", it) }
        return json.toString()
    }

    // ------------------------------------------------------------------------------- streaming

    /** Resolves `width`/`height` against the camera's live sizes and its JPEG-only sizes. */
    private fun requestedSize(camera: CameraDescriptor, query: Map<String, String>): Size? {
        val width = query[PARAM_WIDTH]?.toIntOrNull()
        val height = query[PARAM_HEIGHT]?.toIntOrNull()
        if (width == null || height == null) return null
        return camera.size(width, height)
            ?: camera.jpegSizes.firstOrNull { it.width == width && it.height == height }
    }

    private fun requestedFps(camera: CameraDescriptor, query: Map<String, String>): Int =
        camera.clampFps(query[PARAM_FPS]?.toIntOrNull() ?: defaultFps(camera))

    /** Highest rate the camera advertises; used whenever a client does not ask for one. */
    private fun defaultFps(camera: CameraDescriptor): Int =
        camera.fpsRates.maxOrNull() ?: DEFAULT_FPS

    private fun handleStream(socket: Socket, output: OutputStream, query: Map<String, String>) {
        val cameras = cameraRepository.query()
        // The phone owns the configuration: a client that asks for nothing follows whatever the
        // app has selected (camera + resolution), so both sides cannot fight over it.
        val activeCamera = streamController.activeCamera()
        val cameraId = query[PARAM_CAMERA] ?: activeCamera?.id ?: DEFAULT_CAMERA_ID
        val camera = cameras.find { it.id == cameraId }
            ?: run {
                sendError(output, 404, "unknown camera: $cameraId")
                return
            }

        val hasWidth = query.containsKey(PARAM_WIDTH)
        val hasHeight = query.containsKey(PARAM_HEIGHT)
        val size: Size = when {
            !hasWidth && !hasHeight -> {
                val active = streamController.activeSize()
                if (active != null &&
                    (camera.size(active.width, active.height) != null ||
                        camera.jpegSizes.any { it.width == active.width && it.height == active.height })
                ) {
                    active
                } else {
                    camera.largestSize
                }
            }
            hasWidth && hasHeight -> {
                val width = query[PARAM_WIDTH]!!.toIntOrNull()
                val height = query[PARAM_HEIGHT]!!.toIntOrNull()
                if (width == null || height == null) {
                    sendError(output, 400, "width and height must be integers")
                    return
                }
                requestedSize(camera, query) ?: run {
                    sendError(output, 400, "unsupported resolution: ${width}x${height}")
                    return
                }
            }
            else -> {
                sendError(output, 400, "width and height must be specified together")
                return
            }
        }

        val requestedFps = query[PARAM_FPS]?.let { raw ->
            raw.toIntOrNull() ?: run {
                sendError(output, 400, "fps must be an integer")
                return
            }
        } ?: defaultFps(camera)
        val fps = camera.clampFps(requestedFps)

        val config = StreamConfig(camera, size, fps)
        val session = synchronized(streamLock) {
            val active = currentConfig
            if (active == null || active.key != config.key) {
                // Changing camera/width/height/fps closes the old stream (single active stream).
                closeAllStreamSessions()
                currentConfig = config
                streamController.configure(camera, size, fps)
            }
            val newSession = StreamSession(socket, config, Thread.currentThread())
            streamSessions.add(newSession)
            newSession
        }
        onClientsChanged(streamSessions.size)

        try {
            sendStreamHeaders(output)
            writeFrames(session, output)
        } finally {
            streamSessions.remove(session)
            onClientsChanged(streamSessions.size)
        }
    }

    private fun sendStreamHeaders(output: OutputStream) {
        val head = "HTTP/1.1 200 OK\r\n" +
            "Content-Type: multipart/x-mixed-replace; boundary=frame\r\n" +
            "Cache-Control: no-cache\r\n" +
            "Connection: close\r\n" +
            "\r\n"
        output.write(head.toByteArray(Charsets.US_ASCII))
        output.flush()
    }

    private fun writeFrames(session: StreamSession, output: OutputStream) {
        val hub = streamController.hub
        // Frames published before this session existed belong to an earlier configuration;
        // skip them so a freshly connected client never receives a stale frame.
        var cursor = hub.sequence
        val epoch = streamController.currentEpoch()
        while (!session.socket.isClosed && !Thread.currentThread().isInterrupted) {
            val frame = hub.awaitNext(cursor, 0, epoch) ?: break
            cursor = frame.sequence
            val partHeader = "--frame\r\n" +
                "Content-Type: image/jpeg\r\n" +
                "Content-Length: ${frame.data.size}\r\n" +
                "X-Frame-Age-Ms: ${streamController.lastFrameAgeMs}\r\n" +
                "\r\n"
            output.write(partHeader.toByteArray(Charsets.US_ASCII))
            output.write(frame.data)
            output.write(CRLF_BYTES)
            output.flush()
            deliveredFrames.incrementAndGet()
        }
    }

    private fun closeAllStreamSessions() {
        for (session in streamSessions) {
            session.thread.interrupt()
            try {
                session.socket.close()
            } catch (e: IOException) {
                // Already closed.
            }
        }
        streamSessions.clear()
    }

    // -------------------------------------------------------------------------- snapshot & focus

    /** Applies camera/resolution/fps without streaming, so clients (and LLM agents) can pre-arm. */
    private fun handleConfig(output: OutputStream, query: Map<String, String>) {
        if (clientCount() > 0) {
            sendError(output, 409, "a stream client owns the camera; disconnect it first")
            return
        }
        val cameras = cameraRepository.query()
        val cameraId = query[PARAM_CAMERA] ?: DEFAULT_CAMERA_ID
        val camera = cameras.find { it.id == cameraId }
            ?: run {
                sendError(output, 404, "unknown camera: $cameraId")
                return
            }
        val size = requestedSize(camera, query) ?: camera.largestSize
        val fps = requestedFps(camera, query)
        streamController.configure(camera, size, fps)
        sendJson(
            output,
            STATUS_OK,
            JSONObject()
                .put("ok", true)
                .put("camera", camera.id)
                .put("width", size.width)
                .put("height", size.height)
                .put("fps", fps)
                .put("epoch", streamController.currentEpoch())
                .toString(),
        )
    }

    private fun handleSnapshot(output: OutputStream, query: Map<String, String>) {
        val cameras = cameraRepository.query()
        val cameraId = query[PARAM_CAMERA] ?: DEFAULT_CAMERA_ID
        val camera = cameras.find { it.id == cameraId }
            ?: run {
                sendError(output, 404, "unknown camera: $cameraId")
                return
            }

        // Sequence before any reconfiguration: only frames newer than this count for the snapshot.
        val startSequence = streamController.hub.sequence
        val needsConfigure =
            clientCount() == 0 || streamController.activeCamera()?.camera2Id != camera.camera2Id
        if (needsConfigure) {
            val size = requestedSize(camera, query) ?: camera.largestSize
            streamController.configure(camera, size, requestedFps(camera, query))
        }

        val frame = streamController.hub
            .awaitNext(startSequence, SNAPSHOT_TIMEOUT_MS, streamController.currentEpoch())
            ?.data
            ?: run {
                sendError(output, 503, streamController.lastError ?: "no frame available yet")
                return
            }
        val grid = query[PARAM_GRID] == "1" || query[PARAM_GRID].equals("true", ignoreCase = true)
        // max=0 (or absent) keeps the native size; any positive value caps the long edge.
        val maxWidth = query[PARAM_MAX]?.toIntOrNull() ?: DEFAULT_SNAPSHOT_MAX
        val body = SnapshotRenderer.render(frame, grid, maxWidth)
        sendBinary(output, "image/jpeg", body)
    }

    private fun handleFocus(output: OutputStream, query: Map<String, String>) {
        val policy = query[PARAM_POLICY]?.let { raw ->
            when (raw.lowercase()) {
                "implicit", "auto" -> dev.opencamo.phone.camera.FocusLockPolicy.IMPLICIT
                "always", "lock" -> dev.opencamo.phone.camera.FocusLockPolicy.ALWAYS
                "off", "never" -> dev.opencamo.phone.camera.FocusLockPolicy.OFF
                else -> null
            }
        }
        val lock = query[PARAM_LOCK]?.let { it == "1" || it.equals("true", ignoreCase = true) }
        if (policy != null || lock != null) {
            if (streamController.activeCamera() == null) {
                val cameraId = query[PARAM_CAMERA] ?: DEFAULT_CAMERA_ID
                val camera = cameraRepository.query().find { it.id == cameraId }
                    ?: run {
                        sendError(output, 404, "unknown camera: $cameraId")
                        return
                    }
                streamController.configure(camera, camera.largestSize, defaultFps(camera))
            }
            policy?.let { streamController.setFocusLockPolicy(it) }
            lock?.let { streamController.setFocusLock(it) }
            val state = JSONObject()
                .put("ok", true)
                .put("locked", streamController.focusLocked())
                .put(
                    "policy",
                    streamController.focusLockPolicy()?.name?.lowercase() ?: "implicit",
                )
                .put("distance", streamController.manualFocus() ?: JSONObject.NULL)
            sendJson(output, STATUS_OK, state.toString())
            return
        }
        val distance = query[PARAM_DISTANCE]?.toFloatOrNull()
        if (distance != null) {
            handleFocusDistance(output, query, distance)
            return
        }
        val x = query[PARAM_X]?.toDoubleOrNull()
        val y = query[PARAM_Y]?.toDoubleOrNull()
        if (x == null || y == null || x !in 0.0..1.0 || y !in 0.0..1.0) {
            sendError(output, 400, "x and y must be numbers in 0..1")
            return
        }
        val camera = streamController.activeCamera() ?: run {
            val requested = query[PARAM_CAMERA] ?: DEFAULT_CAMERA_ID
            cameraRepository.query().find { it.id == requested } ?: run {
                sendError(output, 404, "unknown camera: $requested")
                return
            }
        }
        if (streamController.activeCamera() == null) {
            streamController.configure(camera, camera.largestSize, defaultFps(camera))
        }
        streamController.focusAt(x, y)
        sendJson(
            output,
            STATUS_OK,
            JSONObject()
                .put("ok", true)
                .put("x", round3(x))
                .put("y", round3(y))
                .put("camera", camera.id)
                .put("auto_focus", camera.autoFocus)
                .toString(),
        )
    }

    private fun handleFocusDistance(output: OutputStream, query: Map<String, String>, diopters: Float) {
        if (streamController.activeCamera() == null) {
            val cameraId = query[PARAM_CAMERA] ?: DEFAULT_CAMERA_ID
            val camera = cameraRepository.query().find { it.id == cameraId }
                ?: run {
                    sendError(output, 404, "unknown camera: $cameraId")
                    return
                }
            streamController.configure(camera, camera.largestSize, defaultFps(camera))
        }
        val applied = streamController.setFocusDistance(diopters)
            ?: run {
                sendError(output, 400, "camera has a fixed lens (no manual focus)")
                return
            }
        val meters = if (applied <= 0f) 0.0 else 1.0 / applied
        sendJson(
            output,
            STATUS_OK,
            JSONObject()
                .put("ok", true)
                .put("distance", round3(applied.toDouble()))
                .put("meters", if (applied <= 0f) JSONObject.NULL else round3(meters))
                .put("infinity", applied <= 0f)
                .put("max_distance", streamController.activeCamera()?.minFocusDistance ?: 0f)
                .toString(),
        )
    }

    private fun handleFocusAuto(output: OutputStream, query: Map<String, String>) {
        if (streamController.activeCamera() == null) {
            val cameraId = query[PARAM_CAMERA] ?: DEFAULT_CAMERA_ID
            val camera = cameraRepository.query().find { it.id == cameraId }
                ?: run {
                    sendError(output, 404, "unknown camera: $cameraId")
                    return
                }
            streamController.configure(camera, camera.largestSize, defaultFps(camera))
        }
        streamController.focusAuto()
        sendJson(output, STATUS_OK, JSONObject().put("ok", true).put("auto", true).toString())
    }

    private fun handleZoom(output: OutputStream, query: Map<String, String>) {
        val ratio = query[PARAM_RATIO]?.toFloatOrNull()
            ?: run {
                sendError(output, 400, "ratio must be a number")
                return
            }
        if (streamController.activeCamera() == null) {
            val cameraId = query[PARAM_CAMERA] ?: DEFAULT_CAMERA_ID
            val camera = cameraRepository.query().find { it.id == cameraId }
                ?: run {
                    sendError(output, 404, "unknown camera: $cameraId")
                    return
                }
            streamController.configure(camera, camera.largestSize, defaultFps(camera))
        }
        val applied = streamController.setZoom(ratio)
            ?: run {
                sendError(output, 400, "camera does not support zoom")
                return
            }
        val range = streamController.activeCamera()?.zoomRange
        sendJson(
            output,
            STATUS_OK,
            JSONObject()
                .put("ok", true)
                .put("zoom", round1(applied.toDouble()))
                .put("min", range?.lower ?: 1f)
                .put("max", range?.upper ?: 1f)
                .toString(),
        )
    }

    /**
     * Exposure: `?ev=` (auto + compensation), `?lock=1` (freeze the auto loop), or
     * `?iso=&shutter_ns=` (manual, needs MANUAL_SENSOR). No parameters returns the current state.
     */
    private fun handleExposure(output: OutputStream, query: Map<String, String>) {
        val ev = query[PARAM_EV]?.toFloatOrNull()
        val iso = query[PARAM_ISO]?.toIntOrNull()
        val shutterNs = query[PARAM_SHUTTER_NS]?.toLongOrNull()
            ?: query[PARAM_SHUTTER]?.toDoubleOrNull()?.let { (it * 1_000_000_000).toLong() }
        val lock = query[PARAM_LOCK]?.let { it == "1" || it.equals("true", ignoreCase = true) }
        if (ev != null && (iso != null || shutterNs != null)) {
            sendError(output, 400, "use either ev (auto) or iso/shutter_ns (manual), not both")
            return
        }
        if (streamController.activeCamera() == null) {
            val cameraId = query[PARAM_CAMERA] ?: DEFAULT_CAMERA_ID
            val camera = cameraRepository.query().find { it.id == cameraId }
                ?: run {
                    sendError(output, 404, "unknown camera: $cameraId")
                    return
                }
            streamController.configure(camera, camera.largestSize, defaultFps(camera))
        }
        var error: String? = null
        if (ev != null) {
            val applied = streamController.setExposureCompensation(ev)
            if (applied == null) error = "camera does not support exposure compensation"
        } else if (iso != null || shutterNs != null) {
            val applied = streamController.setManualExposure(iso, shutterNs)
            if (applied == null) error = "camera does not support manual exposure (ISO/shutter)"
        }
        if (lock != null) streamController.setExposureLock(lock)
        if (error != null) {
            sendError(output, 400, error)
            return
        }
        sendJson(output, STATUS_OK, exposureJson())
    }

    private fun handleExposureAuto(output: OutputStream, query: Map<String, String>) {
        if (streamController.activeCamera() == null) {
            val cameraId = query[PARAM_CAMERA] ?: DEFAULT_CAMERA_ID
            val camera = cameraRepository.query().find { it.id == cameraId }
                ?: run {
                    sendError(output, 404, "unknown camera: $cameraId")
                    return
                }
            streamController.configure(camera, camera.largestSize, defaultFps(camera))
        }
        streamController.exposureAuto()
        sendJson(output, STATUS_OK, exposureJson())
    }

    /** Automatic-exposure metering: point (tap/coords), scene (full frame) or highlight. */
    private fun handleMetering(output: OutputStream, query: Map<String, String>) {
        val mode = when (query[PARAM_MODE]?.lowercase()) {
            "point" -> dev.opencamo.phone.camera.MeteringMode.POINT
            "scene", "matrix" -> dev.opencamo.phone.camera.MeteringMode.SCENE
            "highlight", "highlights", "brightest" -> dev.opencamo.phone.camera.MeteringMode.HIGHLIGHT
            else -> {
                sendError(output, 400, "mode must be point, scene or highlight")
                return
            }
        }
        if (streamController.activeCamera() == null) {
            val cameraId = query[PARAM_CAMERA] ?: DEFAULT_CAMERA_ID
            val camera = cameraRepository.query().find { it.id == cameraId }
                ?: run {
                    sendError(output, 404, "unknown camera: $cameraId")
                    return
                }
            streamController.configure(camera, camera.largestSize, defaultFps(camera))
        }
        val x = query[PARAM_X]?.toDoubleOrNull()
        val y = query[PARAM_Y]?.toDoubleOrNull()
        if ((x == null) != (y == null)) {
            sendError(output, 400, "x and y must be given together")
            return
        }
        streamController.setMeteringMode(mode, x, y)
        val state = JSONObject(streamController.exposureState())
        state.put("ok", true)
        state.put("mode", mode.name.lowercase())
        sendJson(output, STATUS_OK, state.toString())
    }

    private fun exposureJson(): String {
        val camera = streamController.activeCamera()
        val state = JSONObject(streamController.exposureState())
        state.put("ok", true)
        camera?.let {
            state.put("camera", it.id)
            state.put("ev_min", (it.evRange?.lower ?: 0) * it.evStep)
            state.put("ev_max", (it.evRange?.upper ?: 0) * it.evStep)
            state.put("ev_step", it.evStep)
            state.put("manual_supported", it.manualExposure)
            it.isoRange?.let { iso -> state.put("iso_range", JSONArray().put(iso.lower).put(iso.upper)) }
            it.shutterRange?.let { sh ->
                state.put("shutter_ns_range", JSONArray().put(sh.lower).put(sh.upper))
            }
        }
        return state.toString()
    }

    /** Torch (continuous flash) while streaming. */
    private fun handleTorch(output: OutputStream, query: Map<String, String>) {
        val on = when (query[PARAM_ON]?.lowercase()) {
            "1", "true", "on" -> true
            "0", "false", "off" -> false
            else -> {
                sendError(output, 400, "on must be 1/0")
                return
            }
        }
        if (streamController.activeCamera() == null) {
            val cameraId = query[PARAM_CAMERA] ?: DEFAULT_CAMERA_ID
            val camera = cameraRepository.query().find { it.id == cameraId }
                ?: run {
                    sendError(output, 404, "unknown camera: $cameraId")
                    return
                }
            streamController.configure(camera, camera.largestSize, defaultFps(camera))
        }
        val applied = streamController.setTorch(on)
            ?: run {
                sendError(output, 400, "camera has no flash")
                return
            }
        sendJson(
            output,
            STATUS_OK,
            JSONObject().put("ok", true).put("torch", applied).toString(),
        )
    }

    private fun handleHdr(output: OutputStream, query: Map<String, String>) {
        val on = when (query[PARAM_ON]?.lowercase()) {
            "1", "true", "on" -> true
            "0", "false", "off" -> false
            else -> {
                sendError(output, 400, "on must be 1/0")
                return
            }
        }
        if (streamController.activeCamera() == null) {
            val cameraId = query[PARAM_CAMERA] ?: DEFAULT_CAMERA_ID
            val camera = cameraRepository.query().find { it.id == cameraId }
                ?: run {
                    sendError(output, 404, "unknown camera: $cameraId")
                    return
                }
            streamController.configure(camera, camera.largestSize, defaultFps(camera))
        }
        val applied = streamController.setHdr(on)
            ?: run {
                sendError(output, 400, "camera does not support hdr")
                return
            }
        sendJson(
            output,
            STATUS_OK,
            JSONObject()
                .put("ok", true)
                .put("hdr", applied)
                .put("mechanism", streamController.activeCamera()?.hdrMechanism ?: "none")
                .toString(),
        )
    }

    // ------------------------------------------------------------------------- response writes

    private fun sendJson(output: OutputStream, statusLine: String, body: String) {
        sendBinary(output, "application/json", body.toByteArray(Charsets.UTF_8), statusLine)
    }

    private fun sendBinary(
        output: OutputStream,
        contentType: String,
        body: ByteArray,
        statusLine: String = STATUS_OK,
    ) {
        val head = "HTTP/1.1 $statusLine\r\n" +
            "Content-Type: $contentType\r\n" +
            "Content-Length: ${body.size}\r\n" +
            "Connection: close\r\n" +
            "\r\n"
        output.write(head.toByteArray(Charsets.US_ASCII))
        output.write(body)
        output.flush()
    }

    private fun sendError(output: OutputStream, code: Int, message: String) {
        val statusLine = when (code) {
            400 -> "400 Bad Request"
            404 -> "404 Not Found"
            405 -> "405 Method Not Allowed"
            503 -> "503 Service Unavailable"
            else -> "$code Error"
        }
        sendJson(output, statusLine, JSONObject().put("error", message).toString())
    }

    private fun sendPong(output: OutputStream) {
        val body = PONG.toByteArray(Charsets.UTF_8)
        val head = "HTTP/1.1 200 OK\r\n" +
            "Content-Type: text/plain\r\n" +
            "Content-Length: ${body.size}\r\n" +
            "Connection: close\r\n" +
            "\r\n"
        output.write(head.toByteArray(Charsets.US_ASCII))
        output.write(body)
        output.flush()
    }

    // --------------------------------------------------------------------------- query parsing

    private fun splitTarget(target: String): Pair<String, String?> {
        val index = target.indexOf('?')
        return if (index >= 0) {
            target.substring(0, index) to target.substring(index + 1)
        } else {
            target to null
        }
    }

    private fun parseQuery(query: String?): Map<String, String> {
        if (query.isNullOrEmpty()) return emptyMap()
        return query.split('&')
            .mapNotNull { pair ->
                if (pair.isEmpty()) return@mapNotNull null
                val eq = pair.indexOf('=')
                val key = if (eq >= 0) pair.substring(0, eq) else pair
                val value = if (eq >= 0) pair.substring(eq + 1) else ""
                urlDecode(key) to urlDecode(value)
            }
            .toMap()
    }

    private fun urlDecode(value: String): String {
        if (value.indexOf('%') < 0 && value.indexOf('+') < 0) return value
        val out = StringBuilder(value.length)
        var i = 0
        while (i < value.length) {
            val c = value[i]
            when {
                c == '+' -> {
                    out.append(' ')
                    i++
                }
                c == '%' && i + 2 < value.length -> {
                    val decoded = value.substring(i + 1, i + 3).toIntOrNull(16)
                    if (decoded != null) {
                        out.append(decoded.toChar())
                        i += 3
                    } else {
                        out.append(c)
                        i++
                    }
                }
                else -> {
                    out.append(c)
                    i++
                }
            }
        }
        return out.toString()
    }

    private fun round1(value: Double): Double = kotlin.math.round(value * 10) / 10.0

    private fun round3(value: Double): Double = kotlin.math.round(value * 1000) / 1000.0

    companion object {
        const val DEFAULT_PORT = 47777

        private const val TAG = "OpencamoServer"
        private const val STATUS_OK = "200 OK"
        private const val PROTOCOL_VERSION = 1
        private const val APP_ID = "opencamo"
        private const val APP_VERSION = "0.3.0"

        private const val PATH_CAPABILITIES = "/v1/capabilities"
        private const val PATH_STREAM = "/v1/stream"
        private const val PATH_SNAPSHOT = "/v1/snapshot"
        private const val PATH_CONFIG = "/v1/config"
        private const val PATH_FOCUS = "/v1/focus"
        private const val PATH_FOCUS_AUTO = "/v1/focus/auto"
        private const val PATH_ZOOM = "/v1/zoom"
        private const val PATH_HDR = "/v1/hdr"
        private const val PATH_TORCH = "/v1/torch"
        private const val PATH_EXPOSURE = "/v1/exposure"
        private const val PATH_EXPOSURE_AUTO = "/v1/exposure/auto"
        private const val PATH_METERING = "/v1/metering"
        private const val PATH_STATS = "/v1/stats"
        private const val PATH_PING = "/v1/ping"

        private const val PARAM_CAMERA = "camera"
        private const val PARAM_WIDTH = "width"
        private const val PARAM_HEIGHT = "height"
        private const val PARAM_FPS = "fps"
        private const val PARAM_GRID = "grid"
        private const val PARAM_MAX = "max"
        private const val PARAM_X = "x"
        private const val PARAM_Y = "y"
        private const val PARAM_RATIO = "ratio"
        private const val PARAM_ON = "on"
        private const val PARAM_DISTANCE = "distance"
        private const val PARAM_EV = "ev"
        private const val PARAM_ISO = "iso"
        private const val PARAM_SHUTTER_NS = "shutter_ns"
        private const val PARAM_SHUTTER = "shutter"
        private const val PARAM_LOCK = "lock"
        private const val PARAM_MODE = "mode"
        private const val PARAM_POLICY = "policy"

        private const val DEFAULT_CAMERA_ID = "back"
        private const val DEFAULT_FPS = 30
        private const val DEFAULT_SNAPSHOT_MAX = 960
        private const val SNAPSHOT_TIMEOUT_MS = 8000L

        private const val MAX_HEADER_LINES = 100
        private const val PONG = "pong"
        private val CRLF_BYTES = "\r\n".toByteArray(Charsets.US_ASCII)
    }
}
