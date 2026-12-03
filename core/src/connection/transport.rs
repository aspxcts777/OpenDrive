#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum TransportKind {
    Usb,
    Bluetooth,
    WifiDirect,
    WifiTcp,
}

impl TransportKind {
    pub fn is_wireless(&self) -> bool {
        matches!(
            self,
            TransportKind::Bluetooth | TransportKind::WifiDirect | TransportKind::WifiTcp
        )
    }

    pub fn code(&self) -> i32 {
        match self {
            TransportKind::Usb => 1,
            TransportKind::Bluetooth => 2,
            TransportKind::WifiDirect => 3,
            TransportKind::WifiTcp => 4,
        }
    }

    pub fn from_code(code: i32) -> Option<Self> {
        match code {
            1 => Some(TransportKind::Usb),
            2 => Some(TransportKind::Bluetooth),
            3 => Some(TransportKind::WifiDirect),
            4 => Some(TransportKind::WifiTcp),
            _ => None,
        }
    }

    pub fn label(&self) -> &'static str {
        match self {
            TransportKind::Usb => "USB",
            TransportKind::Bluetooth => "Bluetooth",
            TransportKind::WifiDirect => "Wi-Fi Direct",
            TransportKind::WifiTcp => "Wi-Fi TCP",
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn usb_is_not_wireless() {
        assert!(!TransportKind::Usb.is_wireless());
    }

    #[test]
    fn bluetooth_is_wireless() {
        assert!(TransportKind::Bluetooth.is_wireless());
    }

    #[test]
    fn wifi_direct_is_wireless() {
        assert!(TransportKind::WifiDirect.is_wireless());
    }

    #[test]
    fn wifi_tcp_is_wireless() {
        assert!(TransportKind::WifiTcp.is_wireless());
    }

    #[test]
    fn code_round_trip() {
        for kind in [
            TransportKind::Usb,
            TransportKind::Bluetooth,
            TransportKind::WifiDirect,
            TransportKind::WifiTcp,
        ] {
            assert_eq!(TransportKind::from_code(kind.code()), Some(kind));
        }
        assert_eq!(TransportKind::from_code(99), None);
    }
}
