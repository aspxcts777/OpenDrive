#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum AndroidAutoStage {
    Idle = 0,
    UsbAoaSwitching = 1,
    WaitingForTransport = 2,
    VersionNegotiation = 3,
    TlsHandshake = 4,
    ServiceDiscovery = 5,
    ChannelSetup = 6,
    Streaming = 7,
    Failed = 8,
}

impl AndroidAutoStage {
    pub fn from_code(code: i32) -> Self {
        match code {
            1 => AndroidAutoStage::UsbAoaSwitching,
            2 => AndroidAutoStage::WaitingForTransport,
            3 => AndroidAutoStage::VersionNegotiation,
            4 => AndroidAutoStage::TlsHandshake,
            5 => AndroidAutoStage::ServiceDiscovery,
            6 => AndroidAutoStage::ChannelSetup,
            7 => AndroidAutoStage::Streaming,
            8 => AndroidAutoStage::Failed,
            _ => AndroidAutoStage::Idle,
        }
    }

    pub fn label(&self) -> &'static str {
        match self {
            AndroidAutoStage::Idle => "Idle",
            AndroidAutoStage::UsbAoaSwitching => "USB AOA Switching",
            AndroidAutoStage::WaitingForTransport => "Waiting for Transport",
            AndroidAutoStage::VersionNegotiation => "GAL Version Negotiation",
            AndroidAutoStage::TlsHandshake => "AAP TLS Handshake",
            AndroidAutoStage::ServiceDiscovery => "GAL Service Discovery",
            AndroidAutoStage::ChannelSetup => "Opening AAP Channels",
            AndroidAutoStage::Streaming => "Android Auto Active",
            AndroidAutoStage::Failed => "Android Auto Failed",
        }
    }
}

#[derive(Debug, Clone)]
pub struct AndroidAutoSessionTracker {
    pub stage: AndroidAutoStage,
    pub detail: String,
    pub gal_version: String,
    pub tls_established: bool,
    pub video_frames: u64,
    pub audio_packets: u64,
    pub touch_events: u64,
}

impl AndroidAutoSessionTracker {
    pub fn new() -> Self {
        Self {
            stage: AndroidAutoStage::Idle,
            detail: String::new(),
            gal_version: String::new(),
            tls_established: false,
            video_frames: 0,
            audio_packets: 0,
            touch_events: 0,
        }
    }

    pub fn set_stage(&mut self, stage: AndroidAutoStage, detail: impl Into<String>) {
        self.stage = stage;
        self.detail = detail.into();
        if matches!(
            stage,
            AndroidAutoStage::ServiceDiscovery
                | AndroidAutoStage::ChannelSetup
                | AndroidAutoStage::Streaming
        ) {
            self.tls_established = true;
        } else if stage == AndroidAutoStage::Idle {
            self.tls_established = false;
            self.gal_version.clear();
            self.video_frames = 0;
            self.audio_packets = 0;
            self.touch_events = 0;
        }
    }

    pub fn reset(&mut self) {
        self.set_stage(AndroidAutoStage::Idle, "");
    }
}

impl Default for AndroidAutoSessionTracker {
    fn default() -> Self {
        Self::new()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn tracks_android_auto_stages_and_tls_flag() {
        let mut tracker = AndroidAutoSessionTracker::new();
        assert_eq!(tracker.stage, AndroidAutoStage::Idle);
        assert!(!tracker.tls_established);

        tracker.set_stage(AndroidAutoStage::TlsHandshake, "TLS 1.2");
        assert!(!tracker.tls_established);

        tracker.set_stage(AndroidAutoStage::Streaming, "1920x1080@60");
        assert!(tracker.tls_established);
        assert_eq!(tracker.stage.label(), "Android Auto Active");

        tracker.reset();
        assert_eq!(tracker.stage, AndroidAutoStage::Idle);
        assert!(!tracker.tls_established);
    }
}
