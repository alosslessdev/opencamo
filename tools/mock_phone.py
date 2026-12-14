#!/usr/bin/env python3
"""Mock opencamo phone for smoke-testing the desktop client.

Serves /v1/capabilities, /v1/ping, /v1/stream (multipart MJPEG) and the shared
/v1/settings selection exactly per PROTOCOL.md, generating synthetic JPEG
frames with a frame counter so decode progress is visible.

Usage: python3 tools/mock_phone.py [--port 47777] [--width 640] [--height 480] [--fps 30]
"""
import argparse
import io
import json
import socket
import struct
import threading
import time

from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

try:
    from PIL import Image, ImageDraw
except ImportError:
    Image = None


BOUNDARY = "frame"
_state = {
    "frames": 0,
    "clients": 0,
    "lock": threading.Lock(),
    "frame_bytes": None,   # latest JPEG, updated by generator
    "frame_event": threading.Event(),
    # GET /v1/settings state: last write wins, `seq` advances only on a real change.
    "settings": {"seq": 0, "camera": "back", "width": 0, "height": 0, "fps": 30},
}


def make_frame(width, height, n):
    """Synthetic JPEG frame: moving bar + frame counter, or plain gray if no PIL."""
    if Image is None:
        # Minimal valid JPEG: 1x1 pixel (fallback so streaming logic still testable)
        raise SystemExit("Pillow required: pip install pillow")
    img = Image.new("RGB", (width, height), (30, 30, 40))
    d = ImageDraw.Draw(img)
    x = (n * 8) % width
    d.rectangle([x, 0, min(x + 60, width), height], fill=(0, 200, 120))
    d.text((20, 20), f"opencamo mock  frame={n}", fill=(255, 255, 255))
    buf = io.BytesIO()
    img.save(buf, "JPEG", quality=80)
    return buf.getvalue()


def generator():
    """Frames at whatever size/fps the shared settings currently hold."""
    n = 0
    while True:
        with _state["lock"]:
            settings = _state["settings"]
            width, height, fps = settings["width"], settings["height"], settings["fps"]
        jpeg = make_frame(width, height, n)
        with _state["lock"]:
            _state["frame_bytes"] = jpeg
            _state["frames"] = n
        _state["frame_event"].set()
        n += 1
        time.sleep(1.0 / max(fps, 1))


class Handler(BaseHTTPRequestHandler):
    server_version = "opencamo-mock/0.1"

    def log_message(self, fmt, *args):
        pass

    def do_GET(self):
        path, _, query = self.path.partition("?")
        params = dict(p.split("=", 1) for p in query.split("&") if "=" in p)
        if path == "/v1/ping":
            self._reply(200, b"pong", "text/plain")
        elif path == "/v1/capabilities":
            caps = {
                "protocol": 1,
                "app": "opencamo-mock",
                "version": "0.1.0",
                "device_name": "Mock Phone",
                "cameras": [
                    {
                        "id": "back",
                        "label": "Back camera",
                        "resolutions": [
                            {"width": w, "height": h, "fps": [self.server.fps]}
                            for (w, h) in self.server.sizes
                        ],
                    }
                ],
            }
            self._reply(200, json.dumps(caps).encode(), "application/json")
        elif path == "/v1/settings":
            self._settings(params)
        elif path == "/v1/stream":
            self._stream(params)
        else:
            self._reply(404, json.dumps({"error": "not found"}).encode(),
                        "application/json")

    def _error(self, code, message):
        self._reply(code, json.dumps({"error": message}).encode(), "application/json")

    def _settings(self, params):
        """Read (no params) or partially write the shared selection; last write wins."""
        with _state["lock"]:
            current = dict(_state["settings"])
        if not params:
            self._reply(200, json.dumps({"ok": True, **current}).encode(),
                        "application/json")
            return

        camera = params.get("camera", current["camera"])
        if camera != "back":
            self._error(400, f"unknown camera: {camera}")
            return
        width, height = params.get("width"), params.get("height")
        if (width is None) != (height is None):
            self._error(400, "width and height must be specified together")
            return
        if width is None:
            size = (current["width"], current["height"])
        else:
            try:
                size = (int(width), int(height))
            except ValueError:
                self._error(400, "width and height must be integers")
                return
            if size not in self.server.sizes:
                self._error(400, f"unsupported resolution: {width}x{height}")
                return
        fps = current["fps"]
        if "fps" in params:
            try:
                fps = int(params["fps"])
            except ValueError:
                self._error(400, "fps must be an integer")
                return

        with _state["lock"]:
            applied = (camera, size[0], size[1], fps)
            if applied != (current["camera"], current["width"], current["height"],
                           current["fps"]):
                current["seq"] += 1
                current.update(camera=camera, width=size[0], height=size[1], fps=fps)
                _state["settings"] = dict(current)
        self._reply(200, json.dumps({"ok": True, **current}).encode(),
                    "application/json")

    def _reply(self, code, body, ctype):
        self.send_response(code)
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def _stream(self, params):
        with _state["lock"]:
            settings = _state["settings"]
        width = int(params.get("width", settings["width"]))
        height = int(params.get("height", settings["height"]))
        if (width, height) not in self.server.sizes:
            self._error(400, f"unsupported resolution: {width}x{height}")
            return
        self.send_response(200)
        self.send_header("Content-Type",
                         f"multipart/x-mixed-replace; boundary={BOUNDARY}")
        self.end_headers()
        with _state["lock"]:
            _state["clients"] += 1
        try:
            last_sent = -1
            while True:
                _state["frame_event"].wait(timeout=5)
                _state["frame_event"].clear()
                with _state["lock"]:
                    n = _state["frames"]
                    jpeg = _state["frame_bytes"]
                if jpeg is None or n == last_sent:
                    continue
                last_sent = n
                part = (f"--{BOUNDARY}\r\n"
                        f"Content-Type: image/jpeg\r\n"
                        f"Content-Length: {len(jpeg)}\r\n\r\n").encode() + jpeg + b"\r\n"
                self.wfile.write(part)
                self.wfile.flush()
        except (BrokenPipeError, ConnectionResetError):
            pass
        finally:
            with _state["lock"]:
                _state["clients"] -= 1


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--port", type=int, default=47777)
    ap.add_argument("--width", type=int, default=640)
    ap.add_argument("--height", type=int, default=480)
    ap.add_argument("--fps", type=int, default=30)
    args = ap.parse_args()

    server = ThreadingHTTPServer(("0.0.0.0", args.port), Handler)
    server.fps = args.fps
    # Sizes the phone offers: the configured one plus the usual suspects, so the desktop's
    # resolution picker has something to switch between.
    server.sizes = []
    for size in [(args.width, args.height), (640, 480), (1280, 720), (1920, 1080)]:
        if size not in server.sizes:
            server.sizes.append(size)
    _state["settings"].update(width=args.width, height=args.height, fps=args.fps)
    threading.Thread(target=generator, daemon=True).start()
    print(f"mock phone on :{args.port}  "
          f"{'/'.join(f'{w}x{h}' for w, h in server.sizes)}@{args.fps}")
    server.serve_forever()


if __name__ == "__main__":
    main()
