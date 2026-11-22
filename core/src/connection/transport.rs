#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum TransportKind {
    Usb,
    Bluetooth,
    WifiDirect,
}

impl TransportKind {
    pub fn is_wireless(&self) -> bool {
        matches!(self, TransportKind::Bluetooth | TransportKind::WifiDirect)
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
}
