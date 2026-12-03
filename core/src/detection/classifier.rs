#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum DeviceType {
    IOS,
    Android,
    Unknown,
}

impl DeviceType {
    pub fn code(&self) -> i32 {
        match self {
            DeviceType::Unknown => 0,
            DeviceType::IOS => 1,
            DeviceType::Android => 2,
        }
    }

    pub fn from_code(code: i32) -> Self {
        match code {
            1 => DeviceType::IOS,
            2 => DeviceType::Android,
            _ => DeviceType::Unknown,
        }
    }

    pub fn label(&self) -> &'static str {
        match self {
            DeviceType::Unknown => "Unknown",
            DeviceType::IOS => "Apple iOS",
            DeviceType::Android => "Android",
        }
    }
}

pub struct DeviceIdentity {
    pub vendor_id: Option<u16>,
    pub product_id: Option<u16>,
    pub manufacturer: Option<String>,
    pub product: Option<String>,
}

pub fn classify_device(device: &DeviceIdentity) -> DeviceType {
    const APPLE_VENDOR_ID: u16 = 0x05AC;
    const GOOGLE_VENDOR_ID: u16 = 0x18D1;

    let manufacturer = device
        .manufacturer
        .as_deref()
        .unwrap_or("")
        .to_ascii_lowercase();
    let product = device.product.as_deref().unwrap_or("").to_ascii_lowercase();

    if device.vendor_id == Some(APPLE_VENDOR_ID) {
        if product.contains("iphone") || product.contains("ipad") || product.contains("ipod") {
            return DeviceType::IOS;
        }
        if let Some(pid) = device.product_id {
            if (0x12A0..=0x12AF).contains(&pid) {
                return DeviceType::IOS;
            }
        }
    }

    if device.vendor_id == Some(GOOGLE_VENDOR_ID) {
        if let Some(product_id) = device.product_id {
            // AOA accessory mode (0x2D00..=0x2D05) and Pixel/Android MTP+ADB+AAWireless (0x4EE0..=0x4EE7)
            if (0x2D00..=0x2D05).contains(&product_id)
                || (0x4EE0..=0x4EE7).contains(&product_id)
            {
                return DeviceType::Android;
            }
        }
    }

    if manufacturer.contains("android")
        || product.contains("android")
        || product.contains("aawireless")
        || manufacturer.contains("aawireless")
    {
        return DeviceType::Android;
    }

    DeviceType::Unknown
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn detects_apple_device() {
        let device = DeviceIdentity {
            vendor_id: Some(0x05AC),
            product_id: Some(0x12A8),
            manufacturer: Some("Apple".to_string()),
            product: Some("iPhone".to_string()),
        };

        assert_eq!(classify_device(&device), DeviceType::IOS);
    }

    #[test]
    fn detects_apple_device_from_ios_pid_without_product_string() {
        let device = DeviceIdentity {
            vendor_id: Some(0x05AC),
            product_id: Some(0x12A8),
            manufacturer: Some("Apple Inc.".to_string()),
            product: None,
        };

        assert_eq!(classify_device(&device), DeviceType::IOS);
    }

    #[test]
    fn detects_android_accessory_mode() {
        let device = DeviceIdentity {
            vendor_id: Some(0x18D1),
            product_id: Some(0x2D00),
            manufacturer: Some("Google".to_string()),
            product: Some("Android Accessory".to_string()),
        };

        assert_eq!(classify_device(&device), DeviceType::Android);
    }

    #[test]
    fn detects_aawireless_idle_google_pid() {
        let device = DeviceIdentity {
            vendor_id: Some(0x18D1),
            product_id: Some(0x4EE1),
            manufacturer: None,
            product: None,
        };

        assert_eq!(classify_device(&device), DeviceType::Android);
    }

    #[test]
    fn detects_android_from_product_name() {
        let device = DeviceIdentity {
            vendor_id: Some(0x1234),
            product_id: Some(0x5678),
            manufacturer: Some("Generic".to_string()),
            product: Some("Android Device".to_string()),
        };

        assert_eq!(classify_device(&device), DeviceType::Android);
    }

    #[test]
    fn unknown_device_stays_unknown() {
        let device = DeviceIdentity {
            vendor_id: Some(0x1234),
            product_id: Some(0x5678),
            manufacturer: Some("Generic".to_string()),
            product: Some("USB Device".to_string()),
        };

        assert_eq!(classify_device(&device), DeviceType::Unknown);
    }

    #[test]
    fn incomplete_device_stays_unknown() {
        let device = DeviceIdentity {
            vendor_id: None,
            product_id: None,
            manufacturer: None,
            product: None,
        };

        assert_eq!(classify_device(&device), DeviceType::Unknown);
    }

    #[test]
    fn device_type_code_round_trip() {
        assert_eq!(DeviceType::from_code(DeviceType::IOS.code()), DeviceType::IOS);
        assert_eq!(
            DeviceType::from_code(DeviceType::Android.code()),
            DeviceType::Android
        );
        assert_eq!(DeviceType::from_code(99), DeviceType::Unknown);
    }
}
