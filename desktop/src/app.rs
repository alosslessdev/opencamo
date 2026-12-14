//! egui front-end: connect, camera/resolution selection, live preview,
//! loopback control and the status bar.

use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::Arc;
use std::time::{Duration, Instant};

use crossbeam_channel::{Receiver, Sender};
use eframe::egui;
use parking_lot::Mutex;

use crate::discovery::{self, Phone};
use crate::loopback::{self, DeviceInfo, LoopCmd, LoopStatus, NO_DEVICES_HINT};
use crate::protocol::{self, Camera, Capabilities, Settings, SettingsWrite};
use crate::settings::{self, Reply};
use crate::stream::{
    fetch_capabilities, ConnState, Frame, Sink, StreamCmd, StreamStatus, StreamStats,
};

/// Capabilities fetch results for the UI thread.
type CapsReply = Result<Capabilities, String>;

const AUTO_RECONNECT_LIMIT: u32 = 10;
const AUTO_RECONNECT_DELAY: std::time::Duration = std::time::Duration::from_secs(2);

const TEXTURE_MIN_INTERVAL: Duration = Duration::from_millis(8);

/// Rolling FPS estimator shared by the three counters in the status bar.
struct FpsMeter {
    last_count: u64,
    last_at: Instant,
    fps: f64,
}

impl FpsMeter {
    fn new() -> Self {
        FpsMeter {
            last_count: 0,
            last_at: Instant::now(),
            fps: 0.0,
        }
    }

    /// Feed the cumulative counter; returns the rate over the last window.
    fn tick(&mut self, total: u64) -> f64 {
        let now = Instant::now();
        let dt = now.duration_since(self.last_at).as_secs_f64();
        if dt >= 0.5 {
            self.fps = (total.saturating_sub(self.last_count)) as f64 / dt;
            self.last_count = total;
            self.last_at = now;
        }
        self.fps
    }
}

pub struct App {
    // Connect section
    addr: String,
    caps: Option<Capabilities>,
    caps_error: Option<String>,
    fetching_caps: bool,
    connect_rx: Option<Receiver<CapsReply>>,

    // Settings sync with the phone: last write wins, both UIs follow `seq`
    settings_rx: Option<Receiver<Reply>>,
    settings_writes: Option<Sender<SettingsWrite>>,
    settings_error: Option<String>,
    /// True once the phone has answered a read, so a later failed read is a blip, not a fault.
    settings_read_ok: bool,
    sel_camera: usize,
    sel_resolution: usize,
    /// Revision currently on screen; None until the first read after a (re)connect.
    known_seq: Option<u64>,

    // Stream plumbing
    stream_tx: Sender<StreamCmd>,
    stream_status: Arc<Mutex<StreamStatus>>,
    stream_stats: Arc<StreamStats>,
    frame_rx: Receiver<Arc<Frame>>,
    texture: Option<egui::TextureHandle>,
    last_texture_upload: Option<Instant>,
    /// Phone-reported capture-to-send latency of the newest frame.
    last_age_ms: Option<u32>,
    last_uploaded_frame: Option<u64>,

    // Loopback
    devices: Vec<DeviceInfo>,
    scan_error: Option<String>,
    sel_device: usize,
    loop_tx: Sender<LoopCmd>,
    loop_status: Arc<Mutex<LoopStatus>>,
    loop_written: Arc<AtomicU64>,

    // Auto-reconnect after the phone closes a stream (e.g. its settings changed)
    auto_reconnect: bool,
    auto_retry_at: Option<Instant>,
    auto_retries: u32,
    /// After an explicit connect/apply the phone legitimately closes the previous stream; do not
    /// race it with an automatic reconnect.
    suppress_reconnect_until: Option<Instant>,

    // Discovery
    discovered: Vec<Phone>,
    discovery_tx: Sender<Phone>,
    discovery_rx: Receiver<Phone>,

    // Status bar meters
    delivered_fps: FpsMeter,
    decode_fps: FpsMeter,
    loop_fps: FpsMeter,
}

impl App {
    pub fn new(_cc: &eframe::CreationContext<'_>) -> Self {
        // Frames: bounded(1) latest-wins channels; the producer evicts stale
        // frames inside Sink, the consumer keeps only the newest.
        let (ui_tx, ui_rx) = crossbeam_channel::bounded::<Arc<Frame>>(1);
        let (lb_tx, lb_rx) = crossbeam_channel::bounded::<Arc<Frame>>(1);
        let sink_ui = Sink::new(ui_tx, ui_rx.clone());
        let sink_loop = Sink::new(lb_tx, lb_rx.clone());

        let (discovery_tx, discovery_rx) = crossbeam_channel::unbounded::<Phone>();
        discovery::start_full(discovery_tx.clone());
        let stream_status = Arc::new(Mutex::new(StreamStatus::default()));
        let stream_stats = Arc::new(StreamStats::default());
        let loop_status = Arc::new(Mutex::new(LoopStatus::default()));
        let loop_written = Arc::new(AtomicU64::new(0));

        // Stream reader thread: owns the HTTP socket read loop.
        let (stream_tx, stream_cmd_rx) = crossbeam_channel::unbounded::<StreamCmd>();
        {
            let status = stream_status.clone();
            let stats = stream_stats.clone();
            std::thread::Builder::new()
                .name("opencamo-stream".into())
                .spawn(move || {
                    crate::stream::run_stream_thread(stream_cmd_rx, [sink_ui, sink_loop], status, stats)
                })
                .expect("failed to spawn stream thread");
        }

        // Loopback writer thread.
        let (loop_tx, loop_cmd_rx) = crossbeam_channel::unbounded::<LoopCmd>();
        {
            let status = loop_status.clone();
            let written = loop_written.clone();
            std::thread::Builder::new()
                .name("opencamo-loopback".into())
                .spawn(move || {
                    loopback::run_loopback_thread(loop_cmd_rx, lb_rx, status, written)
                })
                .expect("failed to spawn loopback thread");
        }

        let devices = loopback::scan_devices();
        let scan_error = if devices.is_empty() {
            Some(NO_DEVICES_HINT.to_string())
        } else {
            None
        };

        App {
            addr: "192.168.1.100:47777".to_string(),
            caps: None,
            caps_error: None,
            fetching_caps: false,
            connect_rx: None,
            settings_rx: None,
            settings_writes: None,
            settings_error: None,
            settings_read_ok: false,
            sel_camera: 0,
            sel_resolution: 0,
            known_seq: None,
            stream_tx,
            stream_status,
            stream_stats,
            frame_rx: ui_rx,
            texture: None,
            last_texture_upload: None,
            last_age_ms: None,
            last_uploaded_frame: None,
            sel_device: loopback::default_device_index(&devices),
            auto_reconnect: true,
            auto_retry_at: None,
            auto_retries: 0,
            suppress_reconnect_until: None,
            discovered: Vec::new(),
            discovery_tx,
            discovery_rx,
            devices,
            scan_error,
            loop_tx,
            loop_status,
            loop_written,
            delivered_fps: FpsMeter::new(),
            decode_fps: FpsMeter::new(),
            loop_fps: FpsMeter::new(),
        }
    }

    // ---------------------------------------------------------------- connect

    fn start_connect(&mut self) {
        if self.fetching_caps {
            return;
        }
        let base = protocol::normalize_base(&self.addr);
        if base.is_empty() {
            self.caps_error = Some("Enter the phone's IP address".into());
            return;
        }
        self.caps_error = None;
        self.fetching_caps = true;
        let (tx, rx) = crossbeam_channel::bounded::<CapsReply>(1);
        self.connect_rx = Some(rx);
        std::thread::Builder::new()
            .name("opencamo-caps".into())
            .spawn(move || {
                let result = fetch_capabilities(&base).map_err(|e| format!("{:#}", e));
                let _ = tx.send(result);
            })
            .expect("failed to spawn capabilities thread");
    }

    /// Poll the capabilities fetch result (non-blocking).
    fn poll_discovery(&mut self) {
        while let Ok(phone) = self.discovery_rx.try_recv() {
            if !self.discovered.iter().any(|p| p.addr == phone.addr) {
                self.discovered.push(phone);
                if self.discovered.len() > 8 {
                    self.discovered.remove(0);
                }
            }
        }
    }

    fn poll_caps(&mut self) {
        let Some(rx) = &self.connect_rx else { return };
        let reply = match rx.try_recv() {
            Ok(r) => r,
            Err(crossbeam_channel::TryRecvError::Empty) => return,
            Err(crossbeam_channel::TryRecvError::Disconnected) => {
                self.connect_rx = None;
                self.fetching_caps = false;
                return;
            }
        };
        self.connect_rx = None;
        self.fetching_caps = false;
        match reply {
            Ok(caps) => {
                self.caps = Some(caps);
                self.start_sync();
                self.apply_selection();
            }
            Err(e) => {
                self.caps_error = Some(e);
                self.caps = None;
            }
        }
    }

    // ----------------------------------------------------------- settings sync

    /// Starts syncing settings with the phone at the current address, replacing any previous
    /// sync: dropping the old receiver and sender is what ends the old thread.
    fn start_sync(&mut self) {
        self.stop_sync();
        self.known_seq = None;

        let base = protocol::normalize_base(&self.addr);
        if base.is_empty() {
            return;
        }
        let (reply_tx, reply_rx) = crossbeam_channel::unbounded::<Reply>();
        let (write_tx, write_rx) = crossbeam_channel::unbounded::<SettingsWrite>();
        self.settings_rx = Some(reply_rx);
        self.settings_writes = Some(write_tx);
        std::thread::Builder::new()
            .name("opencamo-settings".into())
            .spawn(move || settings::run(base, reply_tx, write_rx))
            .expect("failed to spawn settings thread");
    }

    /// Ends the settings sync (on Disconnect, or right before a new one starts).
    fn stop_sync(&mut self) {
        self.settings_rx = None;
        self.settings_writes = None;
        self.settings_error = None;
        self.settings_read_ok = false;
    }

    /// Drains everything the sync thread reported since the previous frame.
    fn poll_settings(&mut self) {
        // Taken out of `self` so the loop below is free to mutate it.
        let Some(replies) = self.settings_rx.take() else {
            return;
        };
        while let Ok(reply) = replies.try_recv() {
            match reply {
                Reply::State(settings) => {
                    // The first success after a failed read ends that streak; a rejected write
                    // keeps its message until the user tries again.
                    if !self.settings_read_ok {
                        self.settings_read_ok = true;
                        self.settings_error = None;
                    }
                    self.adopt_settings(settings);
                }
                Reply::Rejected(message) => {
                    self.settings_error = Some(message);
                    // Nothing was applied: re-read the phone and put the panel back on its state.
                    self.known_seq = None;
                }
                Reply::Unreadable(message) => {
                    if !self.settings_read_ok {
                        self.settings_error = Some(message);
                    }
                }
            }
        }
        self.settings_rx = Some(replies);
    }

    /// Shows a state the phone reports. Only a revision newer than the one on screen moves the
    /// controls, and moving them never writes back — that is the whole no-override rule.
    fn adopt_settings(&mut self, settings: Settings) {
        if let Some(known) = self.known_seq {
            if settings.seq <= known {
                return;
            }
        }
        // Anything we cannot map onto the capability list is left alone and retried on the next
        // tick, rather than recorded as seen and lost.
        let Some(caps) = &self.caps else { return };
        let Some(camera) = caps.cameras.iter().position(|c| c.id == settings.camera) else {
            return;
        };
        let Some(resolution) = caps.cameras[camera]
            .resolutions
            .iter()
            .position(|r| r.width == settings.width && r.height == settings.height)
        else {
            return;
        };

        self.sel_camera = camera;
        self.sel_resolution = resolution;
        self.known_seq = Some(settings.seq);
    }

    /// Sends the panel's current selection to the phone. The phone applies it (last write wins)
    /// and answers with the state both UIs must then show.
    fn push_settings(&mut self) {
        let Some(caps) = self.caps.clone() else {
            return;
        };
        let Some(camera) = caps.cameras.get(self.sel_camera) else {
            return;
        };
        let Some(resolution) = camera.resolutions.get(self.sel_resolution) else {
            return;
        };
        let Some(writes) = self.settings_writes.clone() else {
            return;
        };

        self.settings_error = None;
        let _ = writes.send(SettingsWrite {
            camera: camera.id.clone(),
            width: resolution.width,
            height: resolution.height,
        });
    }

    /// Resolution to select for `camera`: the previous size when it offers it, else 1280x720,
    /// else the largest size up to 1280 wide, else the first one.
    fn resolution_for(camera: &Camera, previous: Option<(u32, u32)>) -> usize {
        if let Some((width, height)) = previous {
            if let Some(i) = camera
                .resolutions
                .iter()
                .position(|r| r.width == width && r.height == height)
            {
                return i;
            }
        }
        if let Some(i) = camera
            .resolutions
            .iter()
            .position(|r| r.width == 1280 && r.height == 720)
        {
            return i;
        }
        camera
            .resolutions
            .iter()
            .enumerate()
            .filter(|(_, r)| r.width <= 1280)
            .max_by_key(|(_, r)| r.width * r.height)
            .map(|(i, _)| i)
            .unwrap_or(0)
    }

    /// Connect to the phone's stream. No camera/resolution parameters: the phone's own settings
    /// decide what is streamed (and at which frame rate).
    fn apply_selection(&mut self) {
        let base = protocol::normalize_base(&self.addr);
        if base.is_empty() {
            return;
        }
        let url = protocol::stream_url(&base);
        // The phone closes the old session when its configuration changes; that is not a failure.
        self.suppress_reconnect_until = Some(Instant::now() + Duration::from_secs(4));
        self.auto_retry_at = None;
        self.auto_retries = 0;
        let _ = self.stream_tx.send(StreamCmd::Connect { url });
    }

    fn disconnect(&mut self) {
        self.auto_reconnect = false;
        self.auto_retry_at = None;
        self.stop_sync();
        crate::usb::remove_forward();
        let _ = self.stream_tx.send(StreamCmd::Disconnect);
    }

    /// Reconnects by itself when the phone ends the stream (settings change, app restart).
    fn maybe_auto_reconnect(&mut self) {
        if !self.auto_reconnect || self.caps.is_none() || self.fetching_caps {
            return;
        }
        if let Some(until) = self.suppress_reconnect_until {
            if Instant::now() < until {
                self.auto_retry_at = None;
                return;
            }
            self.suppress_reconnect_until = None;
        }
        let state = self.stream_status.lock().state.clone();
        match state {
            ConnState::Streaming => {
                self.auto_retries = 0;
                self.auto_retry_at = None;
            }
            ConnState::Connecting => {
                self.auto_retry_at = None;
            }
            ConnState::Disconnected | ConnState::Error(_) => {
                if self.auto_retries >= AUTO_RECONNECT_LIMIT {
                    return;
                }
                let now = Instant::now();
                match self.auto_retry_at {
                    None => self.auto_retry_at = Some(now + AUTO_RECONNECT_DELAY),
                    Some(at) if now >= at => {
                        self.auto_retry_at = None;
                        self.auto_retries += 1;
                        self.start_connect();
                    }
                    _ => {}
                }
            }
        }
    }

    // -------------------------------------------------------------- loopback

    fn rescan_devices(&mut self) {
        let previous = self.devices.get(self.sel_device).map(|d| d.path.clone());
        self.devices = loopback::scan_devices();
        self.scan_error = if self.devices.is_empty() {
            Some(NO_DEVICES_HINT.to_string())
        } else {
            None
        };
        self.sel_device = previous
            .and_then(|path| self.devices.iter().position(|d| d.path == path))
            .unwrap_or_else(|| loopback::default_device_index(&self.devices));
    }

    fn loopback_enable(&mut self) {
        if self.devices.is_empty() {
            self.rescan_devices();
            if self.devices.is_empty() {
                let mut s = self.loop_status.lock();
                s.error = Some(NO_DEVICES_HINT.to_string());
                return;
            }
        }
        let Some(dev) = self.devices.get(self.sel_device) else {
            return;
        };
        if !loopback::device_exists(&dev.path) {
            let msg = loopback::module_hint(&dev.path, &"device node vanished");
            self.loop_status.lock().error = Some(msg);
            self.rescan_devices();
            return;
        }
        let _ = self.loop_tx.send(LoopCmd::Enable { path: dev.path.clone() });
    }

    fn loopback_disable(&mut self) {
        let _ = self.loop_tx.send(LoopCmd::Disable);
    }

    // ---------------------------------------------------------------- frames

    /// Drain the preview channel, keeping only the newest frame, and upload
    /// it to the GPU texture at most ~30 times per second.
    fn poll_frames(&mut self, ctx: &egui::Context) {
        let mut latest: Option<Arc<Frame>> = None;
        loop {
            match self.frame_rx.try_recv() {
                Ok(f) => latest = Some(f),
                Err(crossbeam_channel::TryRecvError::Empty) => break,
                Err(crossbeam_channel::TryRecvError::Disconnected) => break,
            }
        }
        let Some(frame) = latest else { return };
        if self.last_uploaded_frame == Some(frame.id) {
            return;
        }
        let now = Instant::now();
        if let Some(t) = self.last_texture_upload {
            if now.duration_since(t) < TEXTURE_MIN_INTERVAL {
                return;
            }
        }
        if let Some(age) = frame.age_ms {
            self.last_age_ms = Some(age);
        }
        let image = egui::ColorImage::from_rgb(
            [frame.width as usize, frame.height as usize],
            &frame.rgb,
        );
        match &mut self.texture {
            Some(tex) => tex.set(image, egui::TextureOptions::LINEAR),
            None => {
                self.texture = Some(ctx.load_texture(
                    "opencamo-preview",
                    image,
                    egui::TextureOptions::LINEAR,
                ));
            }
        }
        self.last_texture_upload = Some(now);
        self.last_uploaded_frame = Some(frame.id);
    }

    // ---------------------------------------------------------------- layout

    /// Re-runs the subnet scan; results arrive through the discovery channel.
    fn scan_network(&mut self) {
        let tx = self.discovery_tx.clone();
        std::thread::spawn(move || {
            for phone in discovery::scan_local_networks(47777) {
                if tx.send(phone).is_err() {
                    break;
                }
            }
        });
    }

    fn ui_connect(&mut self, ui: &mut egui::Ui) {
        ui.horizontal(|ui| {
            ui.label("Phone address:");
            let resp = ui.add(
                egui::TextEdit::singleline(&mut self.addr)
                    .desired_width(220.0)
                    .hint_text("192.168.1.100:47777"),
            );
            let enter = resp.lost_focus() && ui.input(|i| i.key_pressed(egui::Key::Enter));
            let clicked = ui
                .add_enabled(!self.fetching_caps, egui::Button::new("Connect"))
                .clicked();
            let disconnect = ui.button("Disconnect").clicked();
            if clicked || enter {
                self.auto_reconnect = true;
                self.start_connect();
            }
            if disconnect {
                self.disconnect();
            }
            if ui.button("USB (adb)").clicked() {
                match crate::usb::ensure_forward() {
                    Ok(addr) => {
                        self.addr = addr;
                        self.auto_reconnect = true;
                        self.start_connect();
                    }
                    Err(e) => {
                        self.caps_error = Some(format!(
                            "USB: {e} — without adb, enable USB tethering on the phone instead"
                        ));
                    }
                }
            }
            if self.fetching_caps {
                ui.spinner();
                ui.label("Fetching capabilities…");
            }
        });

        ui.horizontal_wrapped(|ui| {
            ui.label("Found on network:");
            if self.discovered.is_empty() {
                ui.weak("none yet");
            } else {
                let mut pick = None;
                for phone in &self.discovered {
                    if ui
                        .button(format!("{} — {}", phone.name, phone.addr))
                        .clicked()
                    {
                        pick = Some(phone.addr.clone());
                    }
                }
                if let Some(addr) = pick {
                    self.addr = addr;
                    self.start_connect();
                }
            }
            if ui.button("Scan").clicked() {
                self.scan_network();
            }
        });

        if let Some(err) = &self.caps_error {
            ui.colored_label(egui::Color32::LIGHT_RED, err);
        }

        if let Some(caps) = self.caps.clone() {
            ui.horizontal(|ui| {
                ui.strong(&caps.device_name);
                ui.label(format!(
                    "{} {} · protocol {}",
                    caps.app, caps.version, caps.protocol
                ));
                if ui.button("Refresh caps").clicked() {
                    self.start_connect();
                }
            });
        }
    }

    /// The desktop's half of the shared settings: same state as the phone's pickers, written
    /// only when the user actually moves a control here.
    fn ui_settings(&mut self, ui: &mut egui::Ui) {
        let Some(caps) = self.caps.clone() else {
            ui.weak("Connect to a phone to change its camera settings.");
            return;
        };
        if caps.cameras.is_empty() {
            ui.colored_label(egui::Color32::LIGHT_RED, "phone reported no cameras");
            return;
        }
        if self.settings_writes.is_none() {
            ui.weak("Disconnected — reconnect to change the camera settings.");
            return;
        }

        let previous_size = caps
            .cameras
            .get(self.sel_camera)
            .and_then(|c| c.resolutions.get(self.sel_resolution))
            .map(|r| (r.width, r.height));

        let cam_labels: Vec<String> = caps
            .cameras
            .iter()
            .map(|c| {
                if c.label.is_empty() {
                    c.id.clone()
                } else {
                    format!("{} ({})", c.label, c.id)
                }
            })
            .collect();

        let mut changed = false;
        ui.horizontal(|ui| {
            ui.label("Camera:");
            egui::ComboBox::from_id_source("cameras")
                .selected_text(
                    cam_labels
                        .get(self.sel_camera)
                        .cloned()
                        .unwrap_or_else(|| "—".into()),
                )
                .show_ui(ui, |ui| {
                    for (i, label) in cam_labels.iter().enumerate() {
                        if ui
                            .selectable_value(&mut self.sel_camera, i, label)
                            .changed()
                        {
                            changed = true;
                        }
                    }
                });
        });

        if changed {
            // A different camera needs a size it actually offers; keep the old one when it has it.
            self.sel_resolution = caps
                .cameras
                .get(self.sel_camera)
                .map(|c| Self::resolution_for(c, previous_size))
                .unwrap_or(0);
        }

        let res_labels: Vec<String> = caps
            .cameras
            .get(self.sel_camera)
            .map(|c| c.resolutions.iter().map(|r| r.label()).collect())
            .unwrap_or_default();

        ui.horizontal(|ui| {
            ui.label("Resolution:");
            egui::ComboBox::from_id_source("resolutions")
                .selected_text(
                    res_labels
                        .get(self.sel_resolution)
                        .cloned()
                        .unwrap_or_else(|| "—".into()),
                )
                .show_ui(ui, |ui| {
                    for (i, label) in res_labels.iter().enumerate() {
                        if ui
                            .selectable_value(&mut self.sel_resolution, i, label)
                            .changed()
                        {
                            changed = true;
                        }
                    }
                });
        });

        if changed {
            self.push_settings();
        }

        if let Some(error) = self.settings_error.clone() {
            ui.colored_label(egui::Color32::LIGHT_RED, error);
        }
    }

    fn ui_preview(&mut self, ui: &mut egui::Ui) {
        match &self.texture {
            None => {
                ui.centered_and_justified(|ui| {
                    ui.label("No frames yet — connect to a phone to start the preview.");
                });
            }
            Some(tex) => {
                let (fw, fh) = (tex.size()[0] as f32, tex.size()[1] as f32);
                let avail = ui.available_size();
                let scale = (avail.x / fw).min(avail.y / fh);
                let size = egui::vec2(fw * scale, fh * scale);
                ui.centered_and_justified(|ui| {
                    ui.image((tex.id(), size));
                });
            }
        }
    }

    fn ui_loopback(&mut self, ui: &mut egui::Ui) {
        ui.heading("Loopback output");
        ui.label("Write frames into a v4l2loopback device so browsers/apps can use it as a webcam.");

        if let Some(err) = &self.scan_error.clone() {
            ui.colored_label(egui::Color32::YELLOW, err);
        }

        ui.horizontal(|ui| {
            if self.devices.is_empty() {
                ui.label("No devices");
            } else {
                let labels: Vec<String> = self.devices.iter().map(|d| d.display()).collect();
                egui::ComboBox::from_id_source("loopback-dev")
                    .selected_text(
                        labels
                            .get(self.sel_device)
                            .cloned()
                            .unwrap_or_else(|| "—".into()),
                    )
                    .show_ui(ui, |ui| {
                        for (i, label) in labels.iter().enumerate() {
                            ui.selectable_value(&mut self.sel_device, i, label);
                        }
                    });
            }
            if ui.button("Rescan").clicked() {
                self.rescan_devices();
            }
        });

        let loop_status = self.loop_status.lock().clone();
        let enabled = loop_status.enabled;
        ui.horizontal(|ui| {
            let label = if enabled { "Disable" } else { "Enable" };
            if ui.button(label).clicked() {
                if enabled {
                    self.loopback_disable();
                } else {
                    self.loopback_enable();
                }
            }
            if enabled {
                ui.spinner();
                ui.label(format!("writing to {}", loop_status.device));
            }
        });

        if let Some(err) = &loop_status.error {
            let color = if loopback::is_missing_device_error(err) {
                egui::Color32::YELLOW
            } else {
                egui::Color32::LIGHT_RED
            };
            ui.colored_label(color, err);
        }
    }

    fn ui_status_bar(&mut self, ui: &mut egui::Ui) {
        let status = self.stream_status.lock().clone();
        let delivered = self.stream_stats.delivered.load(Ordering::Relaxed);
        let decoded = self.stream_stats.decoded.load(Ordering::Relaxed);
        let written = self.loop_written.load(Ordering::Relaxed);

        let d_fps = self.delivered_fps.tick(delivered);
        let dec_fps = self.decode_fps.tick(decoded);
        let l_fps = self.loop_fps.tick(written);

        ui.horizontal_wrapped(|ui| {
            let (color, text) = match &status.state {
                ConnState::Disconnected => (egui::Color32::GRAY, "Disconnected".to_string()),
                ConnState::Connecting => (egui::Color32::YELLOW, "Connecting…".to_string()),
                ConnState::Streaming => (
                    egui::Color32::LIGHT_GREEN,
                    format!("Connected {}", status.url),
                ),
                ConnState::Error(e) => (egui::Color32::LIGHT_RED, format!("Error: {}", e)),
            };
            ui.colored_label(color, text);
            ui.separator();
            ui.label(format!("delivered {:.1} fps", d_fps));
            ui.label(format!("decode {:.1} fps", dec_fps));
            ui.label(format!("loopback {:.1} fps", l_fps));
            ui.separator();
            ui.label(format!("{} frames decoded", decoded));
            if let Some(age) = self.last_age_ms {
                ui.separator();
                ui.label(format!("phone latency {age} ms"));
            }
        });
    }
}

impl eframe::App for App {
    fn update(&mut self, ctx: &egui::Context, _frame: &mut eframe::Frame) {
        self.poll_caps();
        self.poll_settings();
        self.poll_discovery();
        self.poll_frames(ctx);
        self.maybe_auto_reconnect();

        egui::TopBottomPanel::top("connect").show(ctx, |ui| {
            ui.add_space(6.0);
            self.ui_connect(ui);
            ui.add_space(4.0);
            self.ui_settings(ui);
            ui.add_space(6.0);
        });

        egui::TopBottomPanel::bottom("status").show(ctx, |ui| {
            ui.add_space(4.0);
            self.ui_status_bar(ui);
            ui.add_space(4.0);
        });

        egui::SidePanel::right("loopback")
            .resizable(true)
            .default_width(340.0)
            .min_width(280.0)
            .show(ctx, |ui| {
                ui.add_space(8.0);
                self.ui_loopback(ui);
            });

        egui::CentralPanel::default().show(ctx, |ui| {
            self.ui_preview(ui);
        });

        // Keep repainting so channel polls run even with no input events.
        ctx.request_repaint_after(Duration::from_millis(20));
    }
}
