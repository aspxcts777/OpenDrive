# Android Auto Adapter (`:android-auto-adapter`)

Narrow integration boundary between OpenDrive (`:app` + Rust `NativeEngine`) and the upstream `open-headunit` protocol module (`:android-auto-upstream`).

## Public API

- `com.opendrive.androidauto.AndroidAutoAdapterConfig`
  - `TransportMode`: `WIRED_AOA`, `WIRELESS_WIFI`
  - `VideoCodec`: `H264`, `H265`
  - `CoreStages`: stage codes matching `core/src/protocols/android_auto.rs` (`IDLE`, `AOA_HANDSHAKE`, `TLS_SETUP`, `SERVICE_DISCOVERY`, `CHANNEL_OPEN`, `PROJECTION_ACTIVE`, `ERROR`)
- `com.opendrive.androidauto.AndroidAutoSessionAdapter`
  - Manages wired USB AOA (`startWired`) and wireless TCP/Bluetooth/Wi-Fi (`startWireless`, `stop`), `Surface` attachment (`attachSurface`, `detachSurface`), touch events (`dispatchTouch`), night-mode updates (`setNightMode`), and `StateFlow<AndroidAutoSessionSnapshot>` state/stage updates fed back to `NativeEngine`.
  - Coordinates `AndroidAutoProtocolRunner`, `AndroidAutoVideoRenderer` (`MediaCodec`), `AndroidAutoAudioPipeline` (`AudioTrack` + `AudioRecord`), `AndroidAutoKeyStore` (user cert/key URIs or runtime RSA-2048 X.509 certificate), and `AndroidAutoWirelessManager` (Bluetooth RFCOMM WPP + Wi-Fi P2P / LocalOnlyHotspot / TCP port `5288`).

