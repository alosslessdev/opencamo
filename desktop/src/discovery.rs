//! mDNS/DNS-SD discovery of phones advertising `_opencamo._tcp`.
//!
//! The phone publishes `ver=1` and `name=<model>` as TXT records, so a client can offer a list of
//! reachable cameras instead of asking for an IP address.

use std::net::{Ipv4Addr, SocketAddr, SocketAddrV4, TcpStream, UdpSocket};
use std::process::Command;
use std::sync::atomic::{AtomicUsize, Ordering};
use std::sync::Arc;
use std::thread;
use std::time::{Duration, Instant};

use crossbeam_channel::Sender;
use mdns_sd::{ServiceDaemon, ServiceEvent};

pub const SERVICE_TYPE: &str = "_opencamo._tcp.local.";
const SCAN_WORKERS: usize = 64;

/// A phone found on the local network.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Phone {
    /// Device model from the TXT `name` record.
    pub name: String,
    /// `ip:port` to put in the address field.
    pub addr: String,
}

/// Browses in the background and forwards every resolved phone to `tx`.
pub fn start(tx: Sender<Phone>) {
    thread::spawn(move || {
        let daemon = match ServiceDaemon::new() {
            Ok(daemon) => daemon,
            Err(e) => {
                eprintln!("mdns: cannot start daemon: {e}");
                return;
            }
        };
        let events = match daemon.browse(SERVICE_TYPE) {
            Ok(events) => events,
            Err(e) => {
                eprintln!("mdns: browse failed: {e}");
                return;
            }
        };
        while let Ok(event) = events.recv() {
            if let ServiceEvent::ServiceResolved(info) = event {
                let name = info
                    .get_property_val_str("name")
                    .map(str::to_string)
                    .unwrap_or_else(|| info.get_fullname().to_string());
                let port = info.get_port();
                let address = info
                    .get_addresses()
                    .iter()
                    .find(|ip| ip.is_ipv4())
                    .or_else(|| info.get_addresses().iter().next());
                if let Some(ip) = address {
                    if tx.send(Phone { name, addr: format!("{ip}:{port}") }).is_err() {
                        break;
                    }
                }
            }
        }
    });
}

/// All local IPv4 addresses worth probing (Wi-Fi, USB tethering/RNDIS, Ethernet).
///
/// `usb0`/`enp*` from Android USB tethering appears here, which is how the phone is reachable
/// over USB without adb.
pub fn local_ipv4s() -> Vec<Ipv4Addr> {
    let mut addresses = Vec::new();
    if let Ok(output) = Command::new("ip").args(["-4", "-o", "addr", "show"]).output() {
        for line in String::from_utf8_lossy(&output.stdout).lines() {
            // "3: wlan0    inet 192.168.0.11/24 brd 192.168.0.255 scope global wlan0"
            let iface = line.split(':').nth(1).map(str::trim).unwrap_or("");
            if iface == "lo"
                || iface.starts_with("docker")
                || iface.starts_with("br-")
                || iface.starts_with("virbr")
            {
                continue;
            }
            let mut fields = line.split_whitespace();
            while let Some(field) = fields.next() {
                if field == "inet" {
                    if let Some(cidr) = fields.next() {
                        let ip = cidr.split('/').next().unwrap_or("");
                        if let Ok(addr) = ip.parse::<Ipv4Addr>() {
                            if !addr.is_loopback() && !addresses.contains(&addr) {
                                addresses.push(addr);
                            }
                        }
                    }
                }
            }
        }
    }
    if addresses.is_empty() {
        if let Some(addr) = local_ipv4() {
            addresses.push(addr);
        }
    }
    addresses
}

/// Scans every local /24 (Wi-Fi and USB tethering alike).
pub fn scan_local_networks(port: u16) -> Vec<Phone> {
    let mut found: Vec<Phone> = Vec::new();
    for addr in local_ipv4s() {
        for phone in scan_prefix(addr, port) {
            if !found.iter().any(|p| p.addr == phone.addr) {
                found.push(phone);
            }
        }
    }
    found
}

/// Best-effort local IPv4 (no packets are sent: a UDP connect only fills in the route source).
pub fn local_ipv4() -> Option<Ipv4Addr> {
    let socket = UdpSocket::bind("0.0.0.0:0").ok()?;
    socket.connect("192.0.2.1:9").ok()?;
    match socket.local_addr().ok()? {
        SocketAddr::V4(addr) => Some(*addr.ip()),
        SocketAddr::V6(_) => None,
    }
}

/// Probes every host of the local /24 for the opencamo port and confirms it via capabilities.
///
/// mDNS is filtered by some access points, so this is the fallback that always works on a flat LAN.
/// The scan is parallel: a /24 with 64 workers finishes in about a second on Wi-Fi.
fn scan_prefix(local: Ipv4Addr, port: u16) -> Vec<Phone> {
    let octets = local.octets();
    eprintln!(
        "discover: scanning {}.{}.{}.0/24 for port {}",
        octets[0], octets[1], octets[2], port
    );
    let agent = ureq::AgentBuilder::new()
        .timeout_connect(Duration::from_millis(400))
        .timeout_read(Duration::from_secs(2))
        .build();
    let (tx, rx) = crossbeam_channel::unbounded::<Phone>();
    let next_host = Arc::new(AtomicUsize::new(1));
    let open_ports = Arc::new(AtomicUsize::new(0));
    for _ in 0..SCAN_WORKERS {
        let next_host = next_host.clone();
        let open_ports = open_ports.clone();
        let tx = tx.clone();
        let agent = agent.clone();
        thread::spawn(move || loop {
            let host = next_host.fetch_add(1, Ordering::Relaxed);
            if host > 254 {
                break;
            }
            if host == octets[3] as usize {
                continue;
            }
            let ip = Ipv4Addr::new(octets[0], octets[1], octets[2], host as u8);
            let addr = SocketAddrV4::new(ip, port);
            if TcpStream::connect_timeout(&addr.into(), Duration::from_millis(200)).is_err() {
                continue;
            }
            open_ports.fetch_add(1, Ordering::Relaxed);
            let url = format!("http://{ip}:{port}/v1/capabilities");
            let Ok(response) = agent.get(&url).call() else {
                continue;
            };
            let Ok(value) = response.into_json::<serde_json::Value>() else {
                continue;
            };
            if value.get("app").and_then(|v| v.as_str()) != Some("opencamo") {
                continue;
            }
            let name = value
                .get("device_name")
                .and_then(|v| v.as_str())
                .unwrap_or("opencamo")
                .to_string();
            let _ = tx.send(Phone {
                name,
                addr: format!("{ip}:{port}"),
            });
        });
    }
    drop(tx);
    let deadline = Instant::now() + Duration::from_secs(4);
    let mut found = Vec::new();
    while Instant::now() < deadline {
        let remaining = deadline.saturating_duration_since(Instant::now());
        match rx.recv_timeout(remaining.min(Duration::from_millis(200))) {
            Ok(phone) => {
                if !found.iter().any(|p: &Phone| p.addr == phone.addr) {
                    found.push(phone);
                }
            }
            Err(crossbeam_channel::RecvTimeoutError::Timeout) => continue,
            Err(_) => break,
        }
    }
    eprintln!(
        "discover: {} open port(s), {} opencamo device(s)",
        open_ports.load(Ordering::Relaxed),
        found.len()
    );
    found
}

/// Runs discovery in the background: mDNS first, subnet scan as a fallback.
pub fn start_full(tx: Sender<Phone>) {
    start(tx.clone());
    thread::spawn(move || {
        for phone in scan_local_networks(47777) {
            if tx.send(phone).is_err() {
                break;
            }
        }
    });
}

/// Headless helper for `--discover`: browses for [seconds] and returns what was found.
pub fn discover_blocking(seconds: u64) -> Vec<Phone> {
    let (tx, rx) = crossbeam_channel::unbounded();
    start_full(tx);
    let deadline = Instant::now() + Duration::from_secs(seconds);
    let mut found: Vec<Phone> = Vec::new();
    while Instant::now() < deadline {
        let remaining = deadline.saturating_duration_since(Instant::now());
        match rx.recv_timeout(remaining.min(Duration::from_millis(250))) {
            Ok(phone) => {
                if !found.iter().any(|p| p.addr == phone.addr) {
                    found.push(phone);
                }
            }
            Err(crossbeam_channel::RecvTimeoutError::Timeout) => continue,
            Err(_) => break,
        }
    }
    found
}
