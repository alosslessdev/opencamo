//! USB transport: `adb forward` turns the phone's HTTP server into a local port.
//!
//! The phone listens on 0.0.0.0:47777 either way, so USB is just
//! `adb forward tcp:47777 tcp:47777` plus connecting to 127.0.0.1.

use std::net::{SocketAddr, TcpStream};
use std::process::Command;
use std::time::Duration;

pub const LOCAL_ADDR: &str = "127.0.0.1:47777";
const PORT: u16 = 47777;

/// First device serial reported by `adb devices` (state `device`, not `unauthorized`/`offline`).
fn first_adb_serial() -> Result<String, String> {
    let output = Command::new("adb")
        .arg("devices")
        .output()
        .map_err(|e| format!("cannot run adb ({e}); install android-tools"))?;
    let text = String::from_utf8_lossy(&output.stdout);
    for line in text.lines().skip(1) {
        let mut parts = line.split_whitespace();
        let Some(serial) = parts.next() else { continue };
        if parts.next() == Some("device") {
            return Ok(serial.to_string());
        }
    }
    Err("no adb device in state 'device' (authorize USB debugging?)".into())
}

/// Sets up the port forward and returns the local address to connect to.
pub fn ensure_forward() -> Result<String, String> {
    let serial = first_adb_serial()?;
    let status = Command::new("adb")
        .args([
            "-s",
            &serial,
            "forward",
            &format!("tcp:{PORT}"),
            &format!("tcp:{PORT}"),
        ])
        .status()
        .map_err(|e| format!("cannot run adb forward: {e}"))?;
    if !status.success() {
        return Err("adb forward failed (is the phone unlocked?)".into());
    }
    // Confirm the forward actually reaches an HTTP server.
    let addr: SocketAddr = LOCAL_ADDR.parse().expect("static address");
    TcpStream::connect_timeout(&addr, Duration::from_secs(2))
        .map_err(|e| format!("{LOCAL_ADDR} is not reachable after adb forward: {e}"))?;
    Ok(LOCAL_ADDR.to_string())
}

/// Removes the forward (USB unplugged or switching back to Wi-Fi).
pub fn remove_forward() {
    let _ = Command::new("adb")
        .args(["forward", "--remove", &format!("tcp:{PORT}")])
        .status();
}
