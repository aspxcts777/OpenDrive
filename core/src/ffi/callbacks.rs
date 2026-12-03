use std::collections::VecDeque;
use std::sync::{Mutex, OnceLock};

use crate::connection::{ConnectionInfo, SessionEvent, SessionManager, SessionState};
use crate::detection::classifier::DeviceType;
use crate::protocols::android_auto::{AndroidAutoSessionTracker, AndroidAutoStage};
use crate::protocols::carplay::{CarPlaySessionTracker, CarPlayStage};

const MAX_LOG_ENTRIES: usize = 64;

pub struct EngineRuntime {
    pub initialized: bool,
    pub session: SessionManager,
    pub carplay: CarPlaySessionTracker,
    pub android_auto: AndroidAutoSessionTracker,
    pub event_log: VecDeque<String>,
}

impl EngineRuntime {
    fn new() -> Self {
        Self {
            initialized: false,
            session: SessionManager::new(),
            carplay: CarPlaySessionTracker::new(),
            android_auto: AndroidAutoSessionTracker::new(),
            event_log: VecDeque::with_capacity(MAX_LOG_ENTRIES),
        }
    }

    pub fn record_event(&mut self, message: impl Into<String>) {
        if self.event_log.len() >= MAX_LOG_ENTRIES {
            self.event_log.pop_front();
        }
        self.event_log.push_back(message.into());
    }

    pub fn handle_session_event(&mut self, event: SessionEvent) -> Result<(), String> {
        let label = format!("{event:?}");
        match self.session.handle_event(event) {
            Ok(()) => {
                if matches!(self.session.state(), SessionState::Disconnected) {
                    self.carplay.reset();
                    self.android_auto.reset();
                }
                self.record_event(format!("session ok: {label}"));
                Ok(())
            }
            Err(err) => {
                let msg = format!("session rejected ({label}): {err:?}");
                self.record_event(&msg);
                Err(msg)
            }
        }
    }

    pub fn update_carplay_stage(&mut self, stage: CarPlayStage, detail: &str) {
        self.carplay.set_stage(stage, detail);
        self.record_event(format!("carplay={}: {detail}", stage.label()));
    }

    pub fn update_android_auto_stage(&mut self, stage: AndroidAutoStage, detail: &str) {
        self.android_auto.set_stage(stage, detail);
        self.record_event(format!("aa={}: {detail}", stage.label()));
    }

    pub fn active_protocol_label(&self) -> String {
        match self.session.active_connection() {
            Some(ConnectionInfo {
                device: DeviceType::IOS,
                transport,
            }) => format!(
                "CarPlay ({}) - {}",
                transport.label(),
                self.carplay.stage.label()
            ),
            Some(ConnectionInfo {
                device: DeviceType::Android,
                transport,
            }) => format!(
                "Android Auto ({}) - {}",
                transport.label(),
                self.android_auto.stage.label()
            ),
            _ => "Disconnected".to_string(),
        }
    }

    pub fn telemetry_summary(&self) -> String {
        let state = self.session.state_code();
        let conn = self.session.active_connection();
        let device_code = conn.map(|c| c.device.code()).unwrap_or(0);
        let transport_code = conn.map(|c| c.transport.code()).unwrap_or(0);
        let failure = self.session.last_failure_reason().unwrap_or("");
        format!(
            "state={state}|device={device_code}|transport={transport_code}|cp_stage={}|cp_mfi={}|cp_v={}|cp_a={}|aa_stage={}|aa_tls={}|aa_v={}|aa_a={}|label={}|err={failure}",
            self.carplay.stage as i32,
            self.carplay.mfi_authenticated,
            self.carplay.video_frames,
            self.carplay.audio_packets,
            self.android_auto.stage as i32,
            self.android_auto.tls_established,
            self.android_auto.video_frames,
            self.android_auto.audio_packets,
            self.active_protocol_label(),
        )
    }
}

static RUNTIME: OnceLock<Mutex<EngineRuntime>> = OnceLock::new();

pub fn runtime() -> &'static Mutex<EngineRuntime> {
    RUNTIME.get_or_init(|| Mutex::new(EngineRuntime::new()))
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::connection::TransportKind;

    #[test]
    fn runtime_resets_protocol_trackers_on_disconnect() {
        let mut rt = EngineRuntime::new();
        let info = ConnectionInfo {
            device: DeviceType::IOS,
            transport: TransportKind::Usb,
        };
        rt.handle_session_event(SessionEvent::DeviceDetected(info))
            .unwrap();
        rt.handle_session_event(SessionEvent::StartConnection)
            .unwrap();
        rt.update_carplay_stage(CarPlayStage::Streaming, "1280x720");
        assert!(rt.carplay.mfi_authenticated);

        rt.handle_session_event(SessionEvent::Disconnect).unwrap();
        assert_eq!(rt.carplay.stage, CarPlayStage::Idle);
        assert!(!rt.carplay.mfi_authenticated);
    }
}
