# CarPlay Adapter (`:carplay-adapter`)

Narrow integration boundary between OpenDrive (`:app` + Rust `NativeEngine`) and the upstream `xcertplay` module (`:carplay-upstream`).

## Public API

- `com.opendrive.carplay.CarPlayAdapterConfig`
  - `CarPlayTransportMode`: `WIRED`, `WIRELESS`
  - `CarPlayMfiMode`: `LOCAL_FILES` (default — software DER PKCS#7 `.p7b` + unencrypted DER PKCS#8 `.pk8`), `REMOTE`, `USB_CH341`, `LINUX_I2C`
  - `CarPlayHotspotMode`: `WIFI_P2P`, `LOCAL_ONLY_HOTSPOT`, `MANUAL`
  - `CarPlayCoreStage`: stage codes matching `core/src/protocols/carplay.rs` (`IDLE`, `DISCOVERING_MFI`, `AUTHENTICATING_MFI`, `STARTING_WIRELESS`, `WAITING_FOR_DEVICE`, `HANDSHAKING_IAP2`, `HANDSHAKING_AIRPLAY`, `STREAMING`, `FAILED`)
- `com.opendrive.carplay.CarPlaySessionAdapter`
  - Manages lifecycle (`start`, `stop`, `reconnectMfi`, `reconnectPhone`), `.p7b`/`.pk8` cryptographic validation (`validateLocalCredentials`), `Surface` attachment (`attachSurface`, `detachSurface`), touch forwarding (`dispatchTouch`), keyframe requests (`requestKeyframe`), and `StateFlow<CarPlayAdapterState>` state/stage updates fed back to `NativeEngine`.
  - Wraps `CarPlayController`, `AndroidMediaSink`, `CarPlayMediaEngine`, `CarPlayTouchMapper`, `VehicleLocationProvider`, `LocalMfiAuthenticationClient`, `AirPlayIdentity`, `PairingStore`, and `LockdownPairRecord` from `:carplay-upstream`.

