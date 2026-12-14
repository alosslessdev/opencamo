# opencamo

Open-source Camo Studio alternative for Linux: use an Android phone as a webcam
over Wi-Fi **or** USB.

```
┌──────────────────┐  HTTP/MJPEG over Wi-Fi, USB tethering or adb forward
│ Android app      │ ──────────────────────────────────────────────┐
│ Camera2 + mDNS + │  /v1/capabilities  /v1/stream (multipart)     │
│ MJPEG server      │  /v1/settings /v1/snapshot /v1/focus …        ▼
└──────────────────┘                              ┌────────────────────────┐
                                                  │ desktop app (Rust)     │
                                                  │ - egui preview         │
                                                  │ - JPEG decode          │
                                                  │ - writes /dev/videoN   │
                                                  │   (v4l2loopback)       │
                                                  └────────────────────────┘
                                                              │
                                                  any V4L2 app sees a
                                                  normal webcam there
```

## Components

| dir         | what |
|-------------|------|
| `android/`  | Kotlin app: Camera2 capture → MJPEG HTTP server on the phone (port 47777), mDNS advertisement, torch/focus/exposure control |
| `desktop/`  | Rust/egui app: connects to the phone, previews the stream, shares the camera/resolution settings with the phone (last write wins), feeds a v4l2loopback `/dev/videoN` device |
| `mcp/`      | MCP server: snapshots with a coordinate grid, focus (tap or distance), zoom, HDR |
| `tools/`    | `mock_phone.py` — phone simulator for testing the desktop app without a phone |
| `packaging/appimage` | recipe that builds `dist/opencamo-desktop-x86_64.AppImage` |
| `PROTOCOL.md` | wire protocol both sides implement |

## Transports: Wi-Fi or USB

The phone binds `0.0.0.0:47777`, so **there is no mode to switch**: the same server answers on
every interface at the same time. Pick whichever address the client should use.

| Transport | Setup | Client address |
|---|---|---|
| Wi-Fi | Phone and computer on the same network (the app also advertises `_opencamo._tcp`, so the desktop finds it) | `192.168.x.y:47777` |
| USB, no adb | Phone: *Settings → Hotspot & tethering → USB tethering*; the computer gets a `usb0`/RNDIS interface on `192.168.42.0/24` | the tether address (shown in the app, e.g. `192.168.42.129:47777`); desktop *Scan* probes it |
| USB + adb | USB debugging authorized; desktop **USB (adb)** or `opencamo-desktop --usb` | `127.0.0.1:47777` via `adb forward tcp:47777 tcp:47777` |

### Switching to USB (works without Wi-Fi)

1. Plug the cable in.
2. Optional: turn Wi-Fi off — *Settings → Network & internet → Wi-Fi*.
3. On the phone: *Settings → Network & internet → Hotspot & tethering → **USB tethering*** (on
   Honor/MagicOS it lives under *Settings → Mobile network → Personal hotspot* on some builds).
   The computer then shows a new network interface on `192.168.42.0/24`.
4. In the desktop press **Scan**, pick the phone, Connect.

Some ROMs only bring the RNDIS link up when mobile data is active, and the tether subnet varies
(`192.168.42.x`, `172.16.42.x`, `192.168.157.x`, …): the computer must end up on the **same**
subnet as the phone's tether interface, and the app shows the exact address to use. If the host
never gets a lease or ARP fails both ways, the tether data path is not up on that ROM — use the
adb forward below instead, which works over the same cable (verified on the Honor MTN-NX3:
tethering's RNDIS answered no ARP, `adb forward` served the stream immediately). The full diagnosis
and checklist is in [docs/usb-tethering.md](docs/usb-tethering.md).

This works when Wi-Fi fails or is off entirely, including when the phone is on **mobile data**:
tethering turns the USB cable into a network link, and the stream itself travels over that link
(host ↔ phone), not over the cellular connection. Switch back by turning USB tethering off and
using the phone's Wi-Fi address again — nothing else changes, since both transports are served by
the same process.

The app lists every address it can be reached at, tagged with its transport:

```
http://192.168.0.4:47777      (Wi-Fi)
http://192.168.42.129:47777   (USB)
```

Switching transports is therefore only a client-side choice (IP vs localhost); nothing changes on
the phone. USB tethering needs no adb; the adb path additionally removes the forward on
*Disconnect*.

## Does this need DKMS?

The *project* does not need DKMS. Making the stream appear as a normal
`/dev/videoN` webcam does require the `v4l2loopback` kernel module, which on
every mainstream distro is installed **via DKMS** (`v4l2loopback-dkms` package)
so it survives kernel updates:

```sh
# Arch
sudo pacman -S v4l2loopback-dkms linux-headers
# Debian/Ubuntu
sudo apt install v4l2loopback-dkms
# Fedora
sudo dnf install akmod-v4l2loopback kernel-devel
sudo modprobe v4l2loopback devices=1 card_label=opencamo exclusive_caps=1
```

DKMS is just the packaging mechanism for that module — users install it once
and forget it. The desktop app also works without it: the egui preview shows
the phone camera directly, so the whole pipeline is verifiable with no kernel
module and no external apps. The loopback writer is an optional toggle.

Why not implement the webcam as a kernel module ourselves (UVC gadget /
custom chardev)? A custom `/dev/video` driver means signing, Secure Boot
friction, and per-kernel maintenance. Writing into the existing, widely
packaged v4l2loopback is the boring, compatible choice.

## Quick test (no phone needed)

```sh
pip install pillow
python3 tools/mock_phone.py &          # fake phone on :47777
cd desktop && cargo run --release -- --selftest http://127.0.0.1:47777 60
```

## Real usage

1. Install the `android/` app, grant camera permission, press Start.
2. On Linux: `cd desktop && cargo run --release`, enter the phone IP shown in
   the app, Connect, pick camera/resolution, preview.
3. Enable loopback (requires v4l2loopback loaded): pick `/dev/videoN` with
   card label `opencamo`. OBS, browsers, Zoom etc. now see it as a webcam.
