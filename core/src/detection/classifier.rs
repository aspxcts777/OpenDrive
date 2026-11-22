#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum DeviceType {
    IOS,
    Android,
    Unknown,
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

    if device.vendor_id == Some(APPLE_VENDOR_ID) {
        if let Some(product) = &device.product {
            let product = product.to_ascii_lowercase();

            if product.contains("iphone") || product.contains("ipad") || product.contains("ipod") {
                return DeviceType::IOS;
            }
        }
    }

    if device.vendor_id == Some(GOOGLE_VENDOR_ID) {
        if let Some(product_id) = device.product_id {
            if (0x2D00..=0x2D05).contains(&product_id) {
                return DeviceType::Android;
            }
        }
    }

    let manufacturer = device
        .manufacturer
        .as_deref()
        .unwrap_or("")
        .to_ascii_lowercase();

    let product = device.product.as_deref().unwrap_or("").to_ascii_lowercase();

    if manufacturer.contains("android") || product.contains("android") {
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
}
