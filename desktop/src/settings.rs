//! Two-way settings sync with the phone.
//!
//! The phone owns the camera/resolution/fps state and hands out a revision (`seq`) that advances
//! only when a setting really changes. This module drives both directions from a single thread:
//! it re-reads the state every [`POLL_INTERVAL`] and applies whatever the UI asks to write in
//! between, so a write never races a poll and the states it forwards arrive in order.
//!
//! Neither direction echoes: the UI adopts a state only when its revision is newer than the one
//! already on screen, and adopting never produces a write. Combined with the phone's rule that a
//! write matching the current state does not move `seq`, that is what stops the desktop and the
//! phone from overriding each other (PROTOCOL.md).

use std::time::Duration;

use crossbeam_channel::{Receiver, RecvTimeoutError, Sender};

use crate::protocol::{self, Settings, SettingsWrite};
use crate::stream::describe_ureq_error;

/// How often the desktop re-reads the phone's selection.
const POLL_INTERVAL: Duration = Duration::from_millis(750);

/// What the sync thread reports back to the UI.
pub enum Reply {
    /// A selection to show. `seq` decides whether it is newer than what is on screen.
    State(Settings),
    /// The phone refused the write and stayed on its own state, so the panel must revert.
    Rejected(String),
    /// The selection could not be read at all (phone gone, or no `/v1/settings`).
    Unreadable(String),
}

fn call(url: &str) -> anyhow::Result<Settings> {
    let agent = ureq::AgentBuilder::new()
        .timeout_connect(Duration::from_secs(2))
        .timeout_read(Duration::from_secs(2))
        .build();
    match agent.get(url).call() {
        Ok(response) => response
            .into_json::<Settings>()
            .map_err(|e| anyhow::anyhow!("invalid /v1/settings JSON: {e}")),
        Err(e) => anyhow::bail!("{}", describe_ureq_error(e)),
    }
}

/// Read the phone's current selection and revision.
pub fn fetch(base: &str) -> anyhow::Result<Settings> {
    call(&protocol::settings_url(base))
}

/// Write a selection; the phone answers with the state it applied (last write wins).
fn push(base: &str, write: &SettingsWrite) -> anyhow::Result<Settings> {
    call(&protocol::settings_write_url(base, write))
}

/// Runs the sync until the UI drops `writes` or `out`.
pub fn run(base: String, out: Sender<Reply>, writes: Receiver<SettingsWrite>) {
    loop {
        match fetch(&base) {
            Ok(settings) => {
                if out.send(Reply::State(settings)).is_err() {
                    return;
                }
            }
            Err(e) => {
                if out.send(Reply::Unreadable(format!("{e:#}"))).is_err() {
                    return;
                }
            }
        }
        match writes.recv_timeout(POLL_INTERVAL) {
            Ok(write) => {
                let reply = match push(&base, &write) {
                    Ok(settings) => Reply::State(settings),
                    Err(e) => Reply::Rejected(format!("{e:#}")),
                };
                if out.send(reply).is_err() {
                    return;
                }
            }
            Err(RecvTimeoutError::Timeout) => {}
            // The UI dropped its end: disconnecting or reconnecting.
            Err(RecvTimeoutError::Disconnected) => return,
        }
    }
}
