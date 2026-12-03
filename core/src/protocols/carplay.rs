#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum CarPlayStage {
    Idle = 0,
    DiscoveringMfi = 1,
    AuthenticatingMfi = 2,
    StartingWireless = 3,
    WaitingForDevice = 4,
    HandshakingIap2 = 5,
    HandshakingAirPlay = 6,
    Streaming = 7,
    Failed = 8,
}

impl CarPlayStage {
    pub fn from_code(code: i32) -> Self {
        match code {
            1 => CarPlayStage::DiscoveringMfi,
            2 => CarPlayStage::AuthenticatingMfi,
            3 => CarPlayStage::StartingWireless,
            4 => CarPlayStage::WaitingForDevice,
            5 => CarPlayStage::HandshakingIap2,
            6 => CarPlayStage::HandshakingAirPlay,
            7 => CarPlayStage::Streaming,
            8 => CarPlayStage::Failed,
            _ => CarPlayStage::Idle,
        }
    }

    pub fn label(&self) -> &'static str {
        match self {
            CarPlayStage::Idle => "Idle",
            CarPlayStage::DiscoveringMfi => "Loading CarPlay Auth",
            CarPlayStage::AuthenticatingMfi => "Authenticating CarPlay",
            CarPlayStage::StartingWireless => "Starting Wireless Hotspot/BT",
            CarPlayStage::WaitingForDevice => "Waiting for iPhone",
            CarPlayStage::HandshakingIap2 => "iAP2 Control Handshake",
            CarPlayStage::HandshakingAirPlay => "AirPlay RTSP/Pair-Verify",
            CarPlayStage::Streaming => "CarPlay Active",
            CarPlayStage::Failed => "CarPlay Failed",
        }
    }
}

#[derive(Debug, Clone)]
pub struct CarPlaySessionTracker {
    pub stage: CarPlayStage,
    pub detail: String,
    pub mfi_authenticated: bool,
    pub video_frames: u64,
    pub audio_packets: u64,
    pub touch_events: u64,
}

impl CarPlaySessionTracker {
    pub fn new() -> Self {
        Self {
            stage: CarPlayStage::Idle,
            detail: String::new(),
            mfi_authenticated: false,
            video_frames: 0,
            audio_packets: 0,
            touch_events: 0,
        }
    }

    pub fn set_stage(&mut self, stage: CarPlayStage, detail: impl Into<String>) {
        self.stage = stage;
        self.detail = detail.into();
        if matches!(
            stage,
            CarPlayStage::HandshakingIap2
                | CarPlayStage::HandshakingAirPlay
                | CarPlayStage::Streaming
        ) {
            self.mfi_authenticated = true;
        } else if stage == CarPlayStage::Idle {
            self.mfi_authenticated = false;
            self.video_frames = 0;
            self.audio_packets = 0;
            self.touch_events = 0;
        }
    }

    pub fn reset(&mut self) {
        self.set_stage(CarPlayStage::Idle, "");
    }
}

impl Default for CarPlaySessionTracker {
    fn default() -> Self {
        Self::new()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn tracks_carplay_stages_and_mfi_flag() {
        let mut tracker = CarPlaySessionTracker::new();
        assert_eq!(tracker.stage, CarPlayStage::Idle);
        assert!(!tracker.mfi_authenticated);

        tracker.set_stage(CarPlayStage::AuthenticatingMfi, "Local .p7b/.pk8");
        assert!(!tracker.mfi_authenticated);

        tracker.set_stage(CarPlayStage::Streaming, "1280x720@60");
        assert!(tracker.mfi_authenticated);
        assert_eq!(tracker.stage.label(), "CarPlay Active");

        tracker.reset();
        assert_eq!(tracker.stage, CarPlayStage::Idle);
        assert!(!tracker.mfi_authenticated);
    }
}
