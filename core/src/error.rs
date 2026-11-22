#[derive(Debug)]
pub enum OpenDriveError {
    NotInitialized,
    UnsupportedDevice,
    TransportUnavailable,
}
