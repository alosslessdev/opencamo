#!/usr/bin/env python3
"""opencamo MCP server — drive an Android phone camera (opencamo) from an MCP client.

Exposes the phone's HTTP protocol as MCP tools so an assistant or VLM can look at the
live image (optionally with a coordinate grid), then focus, zoom or toggle HDR.

Run over stdio:

    OPENCAMO_URL=http://192.168.0.8:47777 python3 mcp/opencamo_mcp.py

With the phone on USB, forward the port first and keep the default 127.0.0.1 URL:

    adb forward tcp:47777 tcp:47777
"""

from __future__ import annotations

import concurrent.futures
import json
import os
import socket
import subprocess
import urllib.parse
import urllib.request
from typing import Any

from mcp.server.mcpserver import Image, MCPServer

DEFAULT_URL = "http://127.0.0.1:47777"
DEFAULT_PORT = 47777
TIMEOUT_S = float(os.environ.get("OPENCAMO_TIMEOUT", "20"))

_BASE_URL: str | None = os.environ.get("OPENCAMO_URL", "").rstrip("/") or None


def _local_subnets() -> list[str]:
    """Every local /24 we hold an IPv4 address on, as "a.b.c" prefixes."""
    prefixes: list[str] = []
    try:
        out = subprocess.run(
            ["ip", "-4", "-o", "addr", "show", "scope", "global"],
            capture_output=True, text=True, timeout=5,
        ).stdout
    except Exception:
        out = ""
    for line in out.splitlines():
        for token in line.split():
            if "/" in token and token.count(".") == 3:
                addr = token.split("/")[0]
                prefix = ".".join(addr.split(".")[:3])
                if prefix not in prefixes:
                    prefixes.append(prefix)
    return prefixes


def _probe(host: str, port: int = DEFAULT_PORT) -> dict | None:
    """TCP connect + GET /v1/capabilities, confirmed by "app": "opencamo"."""
    try:
        with socket.create_connection((host, port), timeout=0.35):
            pass
    except OSError:
        return None
    url = f"http://{host}:{port}"
    try:
        with urllib.request.urlopen(url + "/v1/capabilities", timeout=3) as response:
            caps = json.loads(response.read())
    except Exception:
        return None
    if caps.get("app") != "opencamo":
        return None
    return {
        "url": url,
        "device": caps.get("device_name"),
        "version": caps.get("version"),
        "protocol": caps.get("protocol"),
    }


def discover(port: int = DEFAULT_PORT, timeout: float = 8.0) -> list[dict]:
    """Find opencamo phones: loopback (adb forward) first, then every local /24."""
    found: list[dict] = []
    candidates = ["127.0.0.1"]
    for prefix in _local_subnets():
        candidates += [f"{prefix}.{i}" for i in range(1, 255)]
    with concurrent.futures.ThreadPoolExecutor(max_workers=256) as pool:
        futures = {pool.submit(_probe, host, port): host for host in candidates}
        for future in concurrent.futures.as_completed(futures):
            if timeout and future.result() is None:
                continue
            device = future.result()
            if device and device["url"] not in [d["url"] for d in found]:
                found.append(device)
    return sorted(found, key=lambda d: (d["url"] != f"http://127.0.0.1:{port}", d["url"]))


def _base_url() -> str:
    """OPENCAMO_URL when set, otherwise the first phone discovery finds (cached)."""
    global _BASE_URL
    if _BASE_URL is None:
        devices = discover()
        _BASE_URL = devices[0]["url"] if devices else DEFAULT_URL
    return _BASE_URL

server = MCPServer(
    name="opencamo",
    instructions=(
        "Controls a phone used as a webcam. Typical loop: call snapshot with grid=true, "
        "read the printed 0..1 axis labels, then call focus(x, y) with the coordinates of "
        "the subject. Use focus_distance(diopters) for deterministic manual focus "
        "(0 = infinity, larger = closer) when autofocus hunts."
    ),
)


def _request(path: str, params: dict[str, Any] | None = None) -> tuple[bytes, str]:
    url = _base_url() + path
    if params:
        clean = {k: v for k, v in params.items() if v not in (None, "")}
        if clean:
            url += "?" + urllib.parse.urlencode(clean)
    with urllib.request.urlopen(url, timeout=TIMEOUT_S) as response:
        return response.read(), response.headers.get("Content-Type", "")


def _json(path: str, params: dict[str, Any] | None = None) -> Any:
    body, _ = _request(path, params)
    return json.loads(body)


@server.tool(
    description=(
        "Scan for opencamo phones (loopback adb forward, then every local /24 on port 47777, "
        "confirmed via /v1/capabilities). Use this when OPENCAMO_URL is unknown or stale; "
        "pass select_url to point the other tools at a specific phone."
    )
)
def find_phones(select_url: str = "") -> dict:
    global _BASE_URL
    devices = discover()
    if select_url:
        _BASE_URL = select_url.rstrip("/")
    elif devices:
        _BASE_URL = devices[0]["url"]
    return {"phones": devices, "active_url": _base_url()}

@server.tool(description="List cameras, resolutions, measured fps, zoom/focus/HDR support.")
def list_cameras() -> dict:
    caps = _json("/v1/capabilities")
    return {
        "device": caps.get("device_name"),
        "version": caps.get("version"),
        "features": caps.get("features"),
        "cameras": [
            {
                "id": cam["id"],
                "label": cam["label"],
                "hidden": cam.get("hidden", False),
                "facing": cam.get("facing"),
                "auto_focus": cam.get("auto_focus"),
                "manual_focus": cam.get("focus", {}).get("manual"),
                "max_distance": cam.get("focus", {}).get("max_distance"),
                "zoom": cam.get("zoom"),
                "hdr": cam.get("hdr"),
                "largest": "{}x{}".format(
                    *max(
                        ((r["width"], r["height"]) for r in cam["resolutions"]),
                        key=lambda size: size[0] * size[1],
                    )
                ),
                "resolutions": [
                    {
                        "size": f'{r["width"]}x{r["height"]}',
                        "fps": r.get("fps"),
                        "measured_fps": r.get("measured_fps"),
                        "path": r.get("path"),
                    }
                    for r in cam["resolutions"][:12]
                ],
            }
            for cam in caps.get("cameras", [])
        ],
    }


@server.tool(
    description=(
        "Grab a single frame. grid=true overlays labelled 0..1 axes so you can pick "
        "focus coordinates from the image. width/height (0 = camera default) choose the "
        "capture size; max_width caps the returned long edge (0 = native)."
    )
)
def snapshot(
    camera: str = "back",
    grid: bool = True,
    max_width: int = 960,
    width: int = 0,
    height: int = 0,
) -> list:
    body, _ = _request(
        "/v1/snapshot",
        {
            "camera": camera,
            "grid": "1" if grid else "0",
            "max": max_width,
            "width": width or None,
            "height": height or None,
        },
    )
    hint = (
        "Coordinates are normalized: x grows right, y grows down, both 0..1, "
        "relative to this image. Call focus(x, y) with the point to focus on."
    )
    return [Image(data=body, format="jpeg"), hint]


@server.tool(description="Tap-to-focus (AF + AE) at normalized coordinates of the image.")
def focus(x: float, y: float, camera: str = "") -> dict:
    return _json("/v1/focus", {"x": x, "y": y, "camera": camera})


@server.tool(
    description=(
        "Manual focus by distance in diopters (1/metre). 0 = infinity, larger = closer; "
        "the camera's max is reported by list_cameras as max_distance."
    )
)
def focus_distance(diopters: float) -> dict:
    return _json("/v1/focus", {"distance": diopters})


@server.tool(description="Manual focus by distance in metres (0 = infinity).")
def focus_distance_meters(meters: float) -> dict:
    diopters = 0.0 if meters <= 0 else 1.0 / meters
    return _json("/v1/focus", {"distance": diopters})


@server.tool(
    description=(
        "LLM-friendly manual focus: percent of the lens range, 0 = infinity, 100 = closest. "
        "Converted to diopters using the camera's advertised max_distance."
    )
)
def focus_position(percent: float, camera: str = "back") -> dict:
    caps = _json("/v1/capabilities")
    entry = next((c for c in caps.get("cameras", []) if c["id"] == camera), None)
    if not entry:
        return {"error": f"unknown camera: {camera}"}
    max_distance = float(entry.get("focus", {}).get("max_distance") or 0.0)
    if max_distance <= 0:
        return {"error": f"{camera} has a fixed lens; manual focus is unavailable"}
    diopters = max(0.0, min(100.0, percent)) / 100.0 * max_distance
    return _json("/v1/focus", {"distance": diopters})


@server.tool(
    description=(
        "Select camera/resolution/fps. This is the shared setting the phone's screen and the "
        "desktop client both show: the last write wins and the answer is the state now in force."
    )
)
def select_camera(camera: str = "back", width: int = 0, height: int = 0, fps: int = 0) -> dict:
    return _json(
        "/v1/settings",
        {
            "camera": camera,
            "width": width or None,
            "height": height or None,
            "fps": fps or None,
        },
    )


@server.tool(
    description=(
        "Freeze the lens where it is (on=true) or resume autofocus. Explicit focus picks lock "
        "implicitly; use focus_policy to change that."
    )
)
def focus_lock(on: bool) -> dict:
    return _json("/v1/focus", {"lock": "1" if on else "0"})


@server.tool(
    description=(
        "Focus lock policy: 'implicit' (lock after a pick, release when the subject leaves), "
        "'always' (stay locked) or 'off' (never lock)."
    )
)
def focus_policy(policy: str) -> dict:
    return _json("/v1/focus", {"policy": policy})


@server.tool(description="Restore continuous autofocus and auto exposure.")
def focus_auto() -> dict:
    return _json("/v1/focus/auto")


@server.tool(description="Set zoom ratio; below 1.0 switches to the ultra-wide sensor when supported.")
def zoom(ratio: float) -> dict:
    return _json("/v1/zoom", {"ratio": ratio})


@server.tool(
    description=(
        "Exposure compensation in EV (auto exposure stays on). Range/step come from "
        "list_cameras -> exposure. Negative darkens, positive brightens."
    )
)
def exposure(ev: float) -> dict:
    return _json("/v1/exposure", {"ev": ev})


@server.tool(
    description=(
        "Manual exposure: ISO and shutter in nanoseconds (needs MANUAL_SENSOR; "
        "list_cameras -> exposure.manual / iso / shutter_ns)."
    )
)
def exposure_manual(iso: int, shutter_ns: int) -> dict:
    return _json("/v1/exposure", {"iso": iso, "shutter_ns": shutter_ns})


@server.tool(
    description=(
        "Auto-exposure metering: 'point' (at x,y if given, else the focus point), "
        "'scene' (full frame) or 'highlight' (meter on the brightest area)."
    )
)
def metering(mode: str, x: float | None = None, y: float | None = None) -> dict:
    return _json("/v1/metering", {"mode": mode, "x": x, "y": y})


@server.tool(description="Freeze or resume the auto exposure loop (AE lock).")
def exposure_lock(on: bool) -> dict:
    return _json("/v1/exposure", {"lock": "1" if on else "0"})


@server.tool(description="Back to full auto exposure (clears EV bias, AE lock and manual ISO/shutter).")
def exposure_auto() -> dict:
    return _json("/v1/exposure/auto")


@server.tool(description="Torch on/off (continuous flash while streaming).")
def torch(on: bool) -> dict:
    return _json("/v1/torch", {"on": "1" if on else "0"})


@server.tool(description="Enable or disable HDR (SCENE_MODE_HDR, or the HAL's vendor HDR key).")
def hdr(on: bool) -> dict:
    return _json("/v1/hdr", {"on": "1" if on else "0"})


@server.tool(description="Show the active configuration, measured fps, clients and focus/zoom state.")
def status() -> dict:
    return _json("/v1/stats")


if __name__ == "__main__":
    server.run()
