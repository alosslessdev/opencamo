# opencamo MCP server

Exposes the phone's HTTP protocol as [MCP](https://modelcontextprotocol.io) tools so an assistant
or a VLM can look at the live image and steer the camera: focus at a point, focus by distance,
zoom, HDR, snapshots.

```
snapshot(grid=true) -> image with labelled 0..1 axes
                         |
                         v
                 focus(x=0.42, y=0.31)
```

## Run

```sh
# Wi-Fi: point at the phone's address shown in the app
OPENCAMO_URL=http://192.168.0.8:47777 python3 mcp/opencamo_mcp.py

# USB: forward the port first, then use the default 127.0.0.1 URL
adb forward tcp:47777 tcp:47777
python3 mcp/opencamo_mcp.py
```

Requires `mcp` (Python SDK) and nothing else — the server speaks HTTP to the phone with the
standard library. It runs over stdio, so an MCP client spawns it:

```json
{
  "mcpServers": {
    "opencamo": {
      "command": "python3",
      "args": ["/home/asdf/opencamo/mcp/opencamo_mcp.py"],
      "env": { "OPENCAMO_URL": "http://192.168.0.8:47777" }
    }
  }
}
```

## Tools

| tool | effect |
|---|---|
| `list_cameras` | cameras, resolutions, `measured_fps`, zoom/focus/HDR support |
| `snapshot(camera, grid, max_width, width, height)` | single JPEG (+ grid) as an MCP image |
| `select_camera(camera, width, height, fps)` | arm the sensor without streaming |
| `focus(x, y)` | AF/AE metering at normalized coordinates of the snapshot |
| `focus_distance(diopters)` | manual focus, `0` = infinity, larger = closer |
| `focus_distance_meters(meters)` | same, expressed in metres |
| `focus_position(percent)` | 0 = infinity … 100 = closest, mapped to the lens range |
| `focus_lock(on)` | freeze the lens now / resume AF |
| `focus_policy(implicit\|always\|off)` | whether explicit picks lock (default implicit, auto-releases) |
| `focus_auto()` | back to continuous AF |
| `zoom(ratio)` | sensor zoom; `< 1` selects the ultra-wide where exposed |
| `torch(on)` | torch / continuous flash while streaming |
| `hdr(on)` | SCENE_MODE_HDR (or the HAL's vendor HDR key) |
| `exposure(ev)` | exposure compensation, auto loop stays on |
| `exposure_manual(iso, shutter_ns)` | manual ISO + shutter (MANUAL_SENSOR) |
| `exposure_lock(on)` | AE lock |
| `exposure_auto()` | clear EV bias, AE lock and manual exposure |
| `metering(mode, x, y)` | `point` / `scene` / `highlight` automatic metering |
| `status()` | active config, measured fps, clients, zoom/HDR state |

Recommended loop for a VLM: `select_camera` (optional) → `snapshot(grid=true)` → read the axis
labels → `focus(x, y)` (or `focus_position(percent)` when the scene has no clear target) →
`snapshot(grid=false)` to verify. `status` reports the armed configuration and measured fps.
