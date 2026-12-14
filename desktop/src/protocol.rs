//! Shared wire-protocol types (see PROTOCOL.md).

use serde::Deserialize;

/// Default TCP port of the phone's HTTP server.
pub const DEFAULT_PORT: u16 = 47777;

#[derive(Debug, Clone, Deserialize)]
pub struct Capabilities {
    pub protocol: u32,
    pub app: String,
    pub version: String,
    pub device_name: String,
    pub cameras: Vec<Camera>,
}

#[derive(Debug, Clone, Deserialize)]
pub struct Camera {
    pub id: String,
    pub label: String,
    pub resolutions: Vec<Resolution>,
}

/// One size a camera can stream. The phone also advertises the frame rates it supports; this
/// client never asks for one (the phone runs each size at its own rate), so it is not read.
#[derive(Debug, Clone, Deserialize)]
pub struct Resolution {
    pub width: u32,
    pub height: u32,
}

impl Resolution {
    /// Resolution-only label for the UI; the phone picks the frame rate itself.
    pub fn label(&self) -> String {
        format!("{}x{}", self.width, self.height)
    }
}

/// The phone's camera/resolution/fps selection plus the revision it changes with.
///
/// Read from `GET /v1/settings`; also the answer to a write. `seq` advances only when a setting
/// really changes, which is what lets both UIs tell "someone moved the selection" from "nothing
/// happened" without either of them echoing state back (see PROTOCOL.md).
#[derive(Debug, Clone, Deserialize)]
pub struct Settings {
    pub seq: u64,
    pub camera: String,
    pub width: u32,
    pub height: u32,
    // The phone also reports `fps`; this client has no frame-rate control, so it neither reads
    // nor writes it and the phone keeps whatever rate it already runs.
}

/// What the desktop asks the phone to apply: camera and size, always sent together so the write
/// is self-contained. Frame rate is deliberately absent (see [Settings]).
#[derive(Debug, Clone)]
pub struct SettingsWrite {
    pub camera: String,
    pub width: u32,
    pub height: u32,
}

/// Strip a leading `http://` / `https://` (case-insensitive), if present.
fn strip_scheme(input: &str) -> &str {
    for (prefix, len) in [("https://", 8usize), ("http://", 7)] {
        if input
            .get(..len)
            .is_some_and(|p| p.eq_ignore_ascii_case(prefix))
        {
            return &input[len..];
        }
    }
    input
}

/// Turn user input like "192.168.1.5", "192.168.1.5:47777" or
/// "http://192.168.1.5:47777/" into a canonical base URL "http://host:port".
/// Any path component is dropped — the result is always a bare origin.
pub fn normalize_base(input: &str) -> String {
    let s = strip_scheme(input.trim());
    // Keep only the authority (host[:port]); drop any path/query/fragment.
    let authority = s.split('/').next().unwrap_or("").trim_end_matches(':');
    if authority.is_empty() {
        return String::new();
    }
    // Append the default port only when the authority has none.
    let has_port = match authority.rfind(':') {
        Some(idx) => {
            let tail = &authority[idx + 1..];
            !tail.is_empty() && tail.chars().all(|c| c.is_ascii_digit())
        }
        None => false,
    };
    if has_port {
        format!("http://{}", authority)
    } else {
        format!("http://{}:{}", authority, DEFAULT_PORT)
    }
}

/// Build the `/v1/stream` URL for the given parameters.
/// Stream URL without parameters: the phone streams whatever camera/resolution its own settings
/// select, at the frame rate that resolution supports.
pub fn stream_url(base: &str) -> String {
    format!("{}/v1/stream", base.trim_end_matches('/'))
}

/// Bare `/v1/settings` URL (reads the current selection).
pub fn settings_url(base: &str) -> String {
    format!("{}/v1/settings", base.trim_end_matches('/'))
}

/// `/v1/settings` URL carrying one write.
pub fn settings_write_url(base: &str, write: &SettingsWrite) -> String {
    format!(
        "{}?camera={}&width={}&height={}",
        settings_url(base),
        write.camera,
        write.width,
        write.height
    )
}

/// If `url` already points at `/v1/stream`, return it unchanged (query
/// parameters preserved); otherwise treat it as a base URL and append the
/// stream path with default params.
pub fn ensure_stream_url(url: &str) -> String {
    let trimmed = url.trim();
    // Strip scheme + authority to inspect just the path.
    let after_scheme = strip_scheme(trimmed);
    let path = after_scheme.split_once('/').map(|(_, p)| p).unwrap_or("");
    if path == "v1/stream" || path.starts_with("v1/stream?") {
        return trimmed.to_string();
    }
    let base = normalize_base(trimmed);
    format!("{}/v1/stream", base.trim_end_matches('/'))
}
