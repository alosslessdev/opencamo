# opencamo phone app (Android)

Turns the phone into a LAN webcam: a small HTTP server serves live MJPEG frames
from the camera, implementing the wire protocol defined in
[`../PROTOCOL.md`](../PROTOCOL.md) on port **47777**.

- Kotlin, min SDK 26, target SDK 34, Camera2 (no CameraX)
- Package: `dev.opencamo.phone`
- Endpoints: `GET /v1/capabilities`, `GET /v1/stream?camera&width&height&fps`,
  `GET /v1/settings` (the camera/resolution selection shared with the desktop),
  `GET /v1/snapshot?grid=1`, `GET /v1/focus?x&y` / `?distance=`, `GET /v1/focus/auto`,
  `GET /v1/zoom?ratio=`, `GET /v1/hdr?on=`, `GET /v1/stats`,
  `GET /v1/ping`
- Raw `ServerSocket` HTTP server (no third-party HTTP library)
- Latest-frame-wins streaming: frames are dropped, never queued, so latency stays
  bounded; multiple clients requesting the same configuration share one stream

## Requirements

- Android Studio (Iguana or newer) **or** a JDK 17 + Android SDK 34 toolchain
- A phone or tablet with Android 8.0 (API 26) or newer
- Phone and desktop on the same Wi-Fi network

## Build

### Android Studio

1. Open Android Studio and choose **Open**, then select this `android/` directory.
2. Let Gradle sync finish (Studio downloads Gradle 8.4 from the wrapper
   properties automatically and generates the wrapper jar if missing).
3. **Build > Make Project** (or **Run > Run 'app'** to install on a device).

### Command line

The Gradle wrapper *properties* are committed but the wrapper jar is not. Either
build with Android Studio (which regenerates it), or generate the wrapper once
with a locally installed Gradle:

```sh
cd android
gradle wrapper --gradle-version 8.4   # one-time, creates gradlew + wrapper jar
./gradlew assembleDebug
```

The APK lands in `app/build/outputs/apk/debug/app-debug.apk`.

## Install

```sh
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Or press **Run** in Android Studio with the device connected/selected.

## USB instead of Wi-Fi

The app does not switch transports: `ServerSocket(47777)` binds `0.0.0.0`, so Wi-Fi, USB
tethering and an `adb forward` all reach the same server at the same time. The address area now
lists every usable address with its transport, e.g.

```
http://192.168.0.4:47777  (Wi-Fi)
http://192.168.42.129:47777  (USB)
```

Two ways to use USB from the computer: enable **USB tethering** on the phone (no adb; the host
gets a `192.168.42.x` interface), or keep USB debugging on and run `adb forward tcp:47777
tcp:47777` from the computer.

Switching is: plug in the cable → optionally turn Wi-Fi off (*Settings → Network & internet →
Wi-Fi*) → *Settings → Network & internet → Hotspot & tethering → USB tethering* on. It works with
no Wi-Fi at all, e.g. on mobile data: the stream goes over the USB link, not the cellular
connection.

The tether subnet depends on the ROM (`192.168.42.x`, `172.16.42.x`, `192.168.157.x`, …) — the
address area lists the exact one, e.g. `http://192.168.157.101:47777  (USB)`, and the computer has
to be on that subnet. If tethering never passes traffic (no DHCP lease / ARP fails), use
`adb forward tcp:47777 tcp:47777` instead — see [../docs/usb-tethering.md](../docs/usb-tethering.md).

## Original USB note

The phone serves plain HTTP, so a USB cable works too — no app changes, just a
port forward (USB is noticeably faster at 1080p than 2.4 GHz Wi-Fi):

```sh
adb forward tcp:47777 tcp:47777    # host:47777 -> phone:47777
curl http://127.0.0.1:47777/v1/ping
curl -o out.mjpeg http://127.0.0.1:47777/v1/stream?width=1920&height=1080
```

Point the desktop app at `127.0.0.1` instead of the phone's LAN address. The
forward disappears when the cable is unplugged or adb restarts; re-run the
command after reconnecting.

## Screen and sleeping

Starting the server sets `FLAG_KEEP_SCREEN_ON` for as long as it runs, because
the CameraX pipeline is bound to the activity lifecycle and would stop with the
screen; stopping the server clears the flag and lets the device sleep again.

## Cameras and resolutions

- Enumeration is Camera2-based and includes ids the HAL resolves but Android leaves out of
  `cameraIdList`; some OEMs ship extra rear sensors that way. They appear as `back2`, `back3`, …
  with `"hidden": true` in capabilities.
- Each camera's `resolutions` are its YUV output sizes (the live pipeline) plus JPEG-only sizes
  when the HAL advertises `getHighResolutionOutputSizes` (`"path": "jpeg"`, otherwise `"yuv"`).
  The requested size is used exactly; nothing is rescaled.
- `measured_fps` per resolution is a one-second EWMA of frames actually delivered, not the
  advertised AE range.
- 108 MP / "ultra high pixel": the main sensor really is 108 MP
  (`SENSOR_INFO_PIXEL_ARRAY_SIZE_MAXIMUM_RESOLUTION = 12000x9000`) and the stock app writes
  9000x12000 JPEGs, but no public Camera2 path exists on this unit:
  `SCALER_STREAM_CONFIGURATION_MAP_MAXIMUM_RESOLUTION` is null, no
  `ULTRA_HIGH_RESOLUTION_SENSOR`/`REMOSAIC_REPROCESSING` capability is advertised, the
  normal stream map lists RAW only up to 4000x3000 (the 12000x9000 entries live in
  `availableStreamConfigurationsMaximumResolution`), and both a JPEG/YUV and a RAW session at
  12000x9000 fail (`onConfigureFailed` / `CameraDevice` error 4) — verified on the MTN-NX3.
  The stock app takes a 12 MP `opaqueRaw` frame and hands it to Honor's vendor pipeline
  (`com.hihonor.servicehost` binder + `pipeline*.json`, surfaces supplied by the service,
  `ServiceHostSession.capture(previewServiceHost, jpegPath, json, …)`) which remosaics/upscales
  and writes the JPEG itself. The HAL gates that with vendor capabilities
  (`com.hihonor.device.capabilities.ultraHighResolutionSensorSupported`,
  `sensorRemosaicSupported`, `superResolutionPictureSize=[12000 9000]`) that are not exposed as
  Camera2 capabilities, so a normal app cannot request it.

## Discovery

While the server runs the app registers `_opencamo._tcp` with Android's `NsdManager`
(TXT `ver=1`, `name=<model>`, port 47777), so desktop clients can find it without typing an IP.
Registration is removed when the server stops.

## Exposure and metering

- Automatic exposure: EV compensation slider (−2…+2 in 1/6 steps on this device), AE lock, and a
  metering mode picker — **Point** (meters at the tap/focus point), **Whole scene** (matrix), or
  **Highlights** (meters the brightest 1/16th cell, refreshed every 2 s, to protect highlights).
- Manual exposure: ISO and shutter time (`/v1/exposure?iso=&shutter_ns=`, range per camera), with
  `CONTROL_AE_MODE_OFF`; **Auto** returns to the AE loop.
- Tapping the preview or calling `/v1/focus?x&y` moves the metering point in Point mode.

## Preview, focus and HDR

- The app shows a live preview. Tap it to focus and meter exposure at that point; the slider
  under the preview sets focus distance in diopters (0 = infinity) for deterministic manual focus
  where the lens supports it, and **Auto** returns to continuous AF.
- An explicit focus pick locks the lens by default (`policy=implicit`): the AF scan runs, then the
  lens freezes. The lock releases automatically when the locked area stops looking like the
  subject (luma/contrast watch) or when auto focus is requested; `policy=always` keeps it locked
  until released, `policy=off` never locks. **Lock focus** freezes the lens on demand.
- HDR toggles the standard `CONTROL_SCENE_MODE_HDR` (the HAL advertises scene mode 18 on every
  camera); the vendor `*HDRMode*` request key is used only when the scene mode is missing.

## Permissions

- **CAMERA** – requested at runtime the first time you tap *Start server*.
  Denying it prevents streaming; grant it in system settings if you dismissed
  the dialog.
- **INTERNET** and **ACCESS_WIFI_STATE** – normal permissions declared in the
  manifest, granted at install time (the latter is used to display the device
  IP).

## Usage

1. Connect the phone to the same Wi-Fi network as the desktop.
2. Open the app. It shows the address, e.g. `http://192.168.1.23:47777` and pickers for camera
   and resolution (read live from the device's Camera2 capabilities — nothing is hardcoded).
   The stream always runs at the camera's highest supported frame rate.
3. Tap **Start server** and grant the camera permission. The status area shows
   server state, connected clients, delivered FPS and the active stream
   configuration.
4. From the desktop, probe and stream:

```sh
curl http://192.168.1.23:47777/v1/ping          # -> pong
curl http://192.168.1.23:47777/v1/capabilities  # -> JSON camera list
curl http://192.168.1.23:47777/v1/stream > out.mjpeg   # multipart MJPEG
```

All stream parameters are optional: `camera` (default `back`), `width`/`height`
(default: largest supported size) and `fps` (default 30, clamped to the nearest
supported rate). Unsupported sizes answer `400`, unknown cameras `404`, both
with a JSON `{"error": "..."}` body.

The MJPEG stream uses boundary `frame`; each part carries
`Content-Type: image/jpeg` and `Content-Length`, so any MJPEG client (or a
v4l2loopback writer) can consume it directly.

## Notes

- Only one stream configuration is active at a time: requesting a different
  camera/resolution/fps closes the previous stream, per the protocol. Clients
  requesting the *same* configuration are served concurrently.
- The camera keeps running while the server is up so the first frame arrives
  immediately; tap **Stop server** to release the camera.
