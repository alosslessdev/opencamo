# opencamo wire protocol v1

## Transport

The phone runs an HTTP/1.1 server on TCP **47777**, bound to `0.0.0.0`: Wi-Fi, USB tethering and
an `adb forward` reach the same instance simultaneously, so the protocol has no notion of a
"mode". Clients choose the address:

- Wi-Fi: the phone's LAN address, optionally discovered via `_opencamo._tcp` (below).
- USB tethering (no adb): the `192.168.42.x` address the phone hands out over RNDIS.
- USB via adb: `adb forward tcp:47777 tcp:47777` on the computer, then `127.0.0.1:47777`.

Transport only changes latency/bandwidth; every endpoint behaves identically.

The phone (Android) runs a small HTTP server on the LAN. The desktop connects to it.
Transport: HTTP/1.1 over TCP, default port **47777**. All JSON is UTF-8.

Why MJPEG: every frame is an independent JPEG — trivially decodable on the
desktop (`image` crate), no codec licensing, sub-frame latency, and it can be
written straight into a v4l2loopback device configured for MJPEG. H.264 is a
possible v2 addition (`/v1/stream?format=h264`), not required for v1.

## Discovery (optional, convenience)

The phone advertises `_opencamo._tcp` over mDNS/DNS-SD (Android `NsdManager`) while the server
runs, with TXT records:

- `ver=1`
- `name=<human readable device name>`

The service instance is `opencamo-<model>`; the SRV port is 47777.

Manual IP entry is always supported. Many access points filter multicast, so clients SHOULD also
offer a fallback: probe the local /24 for TCP 47777 and confirm with `GET /v1/capabilities`
(`"app": "opencamo"`). The desktop client does exactly this (`--discover`, or the *Scan* button).

## Endpoints

### `GET /v1/capabilities`

Response `200`, `Content-Type: application/json`:

```json
{
  "protocol": 1,
  "app": "opencamo",
  "version": "0.1.0",
  "device_name": "Pixel 7",
  "cameras": [
    {
      "id": "back",
      "label": "Back camera",
      "resolutions": [
        { "width": 1280, "height": 720, "fps": [30] },
        { "width": 1920, "height": 1080, "fps": [30] }
      ]
    },
    {
      "id": "front",
      "label": "Front camera",
      "resolutions": [
        { "width": 640, "height": 480, "fps": [30] }
      ]
    }
  ]
}
```

Rules:
- `fps` lists the discrete frame rates the phone can deliver for that
  resolution. The phone MUST re-query its camera list on capabilities request
  so hot-plugged/switched cameras appear.
- Resolution list MUST come from the camera's
  `StreamConfigurationMap.getOutputSizes(SurfaceHolder::class.java)` (or
  CameraX `Camera2CameraInfo` supported resolutions), not hardcoded.

### `GET /v1/stream`

Query parameters:

| param     | required | default | notes |
|-----------|----------|---------|-------|
| `camera`  | no       | current `/v1/settings` | camera `id` from capabilities |
| `width`   | no       | current `/v1/settings` | must be a supported size, else `400` |
| `height`  | no       | paired with width | |
| `fps`     | no       | current `/v1/settings` | clamped to a supported rate |

Response: `200`, `Content-Type: multipart/x-mixed-replace; boundary=frame`

Each part:

```
--frame\r\n
Content-Type: image/jpeg\r\n
Content-Length: <n>\r\n
\r\n
<n bytes of JPEG>\r\n
```

- The phone MUST drop frames rather than queue them (latest-frame-wins) so
  latency stays bounded.
- Changing `width`/`height`/`fps`/`camera` requires a new request; the phone
  closes the old stream when a new one is requested (single active stream).
- `400` with JSON `{"error": "..."}` for bad params, `404` for unknown camera.
- `fps` in capabilities is the advertised rate; `measured_fps` (per resolution) is the live
  one-second EWMA of frames actually delivered for that size, absent until something streamed.
- `path` is `yuv` for the normal live pipeline and `jpeg` for HAL-JPEG-only sizes.
- Cameras not present in `cameraIdList` (some OEMs hide extra rear sensors) are still listed with
  `"hidden": true` when the HAL lets them be opened.
- Sending any of `camera`/`width`/`height`/`fps` writes those settings (below) and re-opens the
  stream; omitting them follows the current settings.

### `GET /v1/settings`

The camera/resolution/fps selection: the one piece of state every UI reads and writes — the
phone's pickers, the desktop client's panel, and any other client. With no parameters it reads:

```json
{"ok":true,"seq":7,"camera":"back","width":1280,"height":720,"fps":30}
```

`seq` is a revision that advances by exactly one whenever a setting really changes.

To write, repeat the request with any subset of `camera`, `width`, `height`, `fps`; omitted
parameters keep their current value:

```
GET /v1/settings?camera=front&width=640&height=480
```

Rules:

- **Last write wins, nobody owns it.** Whoever sends a setting last applies it, and the response
  is the state every UI must then show. A write that matches the current state changes nothing
  and does not advance `seq`, so two UIs that already agree can never fight over it — no side
  ever has to echo back what it just received.
- Clients poll this endpoint and re-read their controls **only** when `seq` is newer than the
  last one they saw. Adopting a state must never trigger a write of its own.
- `width`/`height` must be given together and must be one of the camera's sizes, else `400`.
  Changing only `camera` keeps the current size when the new camera supports it and falls back to
  its largest size otherwise. `fps` is clamped to the camera's supported rates. Unknown camera →
  `400`.
- Writing closes the active `/v1/stream` session (single active stream); clients reconnect and
  receive the new configuration.

### `GET /v1/snapshot?camera&width&height&fps&grid&max`

Single `image/jpeg` of the current stream (configures the camera when no stream client owns it).
`grid=1` overlays labelled 0..1 axes (10% steps, 0.5 emphasised) so a human or a VLM can read off
coordinates; `max` caps the long edge (default 960, `0` keeps native).
`503` when no frame is available within the timeout.

### `GET /v1/focus?x&y`

Tap-to-focus: AF and AE metering at normalized coordinates of the *streamed* (upright) image,
`x`/`y` in 0..1. Response: `{"ok":true,"x":..,"y":..,"camera":"back","auto_focus":true}`.
This is the tap-to-focus form; the manual form uses `distance` instead of `x`/`y`.

### `GET /v1/focus?lock=<0|1>&policy=<implicit|always|off>`

`lock=1` freezes the lens at its current position (no re-focus, AE keeps running); `lock=0`
resumes autofocus. `policy` decides what an explicit pick (tap or `?x&y`) does:

- `implicit` (default) – scan, then freeze the lens; automatically resume when the locked area
  stops looking like the subject (luma/contrast watch).
- `always` – stay locked until `lock=0` or `/v1/focus/auto`.
- `off` – never lock; a pick only moves the AF metering region.

### `GET /v1/focus?distance=<diopters>`

Manual focus by distance: `1/metre`, `0` = infinity, clamped to the camera's
`max_distance` (from capabilities). Deterministic — no hunting. `400` when the lens is fixed.

### `GET /v1/focus/auto`

Restores continuous AF/AE (clears manual distance and metering regions).

### `GET /v1/zoom?ratio=<float>`

Sensor zoom ratio, clamped to the camera's `zoom` range (values < 1 select the ultra-wide on
devices that expose it). Response: `{"ok":true,"zoom":2.0,"min":1.0,"max":8.0}`.

### `GET /v1/hdr?on=<0|1>`

HDR capture. Uses the standard Camera2 `CONTROL_SCENE_MODE = CONTROL_SCENE_MODE_HDR`; when the HAL
does not advertise that scene mode the phone falls back to a vendor `*HDRMode*` request key.
Response: `{"ok":true,"hdr":true,"mechanism":"scene_mode"}`; `400` when neither exists.

### `GET /v1/exposure?ev=<float>`

Auto exposure with compensation. Applied value is clamped to the camera's range
(`exposure.ev_min`/`ev_max` in capabilities) and returned with the resulting state.

### `GET /v1/exposure?iso=<int>&shutter_ns=<long>`

Manual exposure: `CONTROL_AE_MODE_OFF` with `SENSOR_SENSITIVITY` and `SENSOR_EXPOSURE_TIME`
(also accepts `shutter=<seconds>`). Requires `MANUAL_SENSOR`; values are clamped to
`exposure.iso` / `exposure.shutter_ns`. `400` when the camera has no manual sensor.

### `GET /v1/exposure?lock=<0|1>`

AE lock: freezes the exposure the auto loop settled on (or resumes it).

### `GET /v1/metering?mode=point|scene|highlight[&x&y]`

Automatic-exposure metering strategy:

- `point` – meter a weighted region at `x`/`y` (normalized), or at the last tap point / frame
  centre when omitted. Tapping the preview also moves the metering point.
- `scene` – no AE region: full-frame matrix metering.
- `highlight` – meter the brightest 1/16th cell of the current frame to protect highlights;
  refreshed every 2 s while active.

### `GET /v1/exposure/auto`

Clears EV bias, AE lock and manual ISO/shutter.

All exposure calls return `{"ok":true,"ev":..,"ev_index":..,"lock":..,"iso":..,"shutter_ns":..,
"manual":..}` plus the camera's ranges.

### `GET /v1/torch?on=<0|1>`

Torch (continuous flash) while streaming, implemented as
`FLASH_MODE_TORCH` on the repeating request. `400` when the camera has no flash; capabilities
report `"flash": true|false`.

### Latency

Each stream part carries `X-Frame-Age-Ms: <n>` — capture-to-send time on the phone (camera
pipeline + encode). `/v1/stats` exposes the same as `latency.frame_age_ms` plus
`latency.encode_ms`.

### `GET /v1/stats`

`{"clients":0,"delivered":123,"zoom":1.0,"hdr":false,"active":{"camera":"back","width":1280,
"height":720,"fps":30,"measured_fps":29.8}}` plus `"error"` when the camera pipeline reported one.

### `GET /v1/ping`

Response: `200`, body `pong`. Used by the desktop to probe a candidate address.

## Errors

Non-2xx responses carry `Content-Type: application/json` body:
`{"error": "<message>"}`.

## Versioning

Breaking changes bump `protocol` in `/v1/capabilities` and add `/v2/...`
endpoints. v1 clients MUST check `"protocol": 1`.
