# OpenDrive Architecture Notes

## Component Boundaries

1. **Android Application (`:app`, `com.opendrive`)**
   - `MainActivity`: Entry point, runtime permission requests (`BLUETOOTH_CONNECT`, `NEARBY_WIFI_DEVICES`, `ACCESS_FINE_LOCATION`, `RECORD_AUDIO`), USB attach intent handling, document pickers for MFi `.p7b`/`.pk8` and AA cert/key files, and Jetpack Compose navigation (`HomeScreen`, `ProjectionScreen`, `SettingsScreen`).
   - `OpenDriveSessionCoordinator`: Application singleton bridging `NativeEngine` (Rust), `CarPlaySessionAdapter`, `AndroidAutoSessionAdapter`, `UsbManager`, `BluetoothManager`, and `WifiDirectManager`. Owns `StateFlow<OpenDriveUiState>` and guarantees exclusive active session ownership.
   - `OpenDriveService`: Foreground service (`connectedDevice | mediaPlayback`) keeping wired and wireless sessions active.
   - `usb/` (`UsbManager`, `UsbPermissionReceiver`): Enumerates USB devices, classifies them via Rust `NativeEngine.classifyUsbDevice`, and gates access behind explicit Android USB host permissions.
   - `wireless/` (`BluetoothManager`, `WifiDirectManager`): Inspects bonded phones, Wi-Fi Direct capability, 5 GHz support, and wireless runtime permissions.

2. **Rust Core (`core/`, `libopendrive.so`)**
   - `detection/classifier.rs`: Vendor/Product ID and descriptor-based classification (`IOS`, `Android`, `Unknown`), including Apple (`0x05AC`), Google AOA (`0x18D1:0x2D00..0x2D05`), and AAWireless (`0x18D1:0x4EE0..0x4EE7`).
   - `connection/session.rs` & `transport.rs`: Deterministic `SessionManager` finite state machine (`Disconnected`, `DeviceDetected`, `Connecting`, `Connected`, `Failed`) supporting `Usb`, `Bluetooth`, `WifiDirect`, and `WifiTcp`.
   - `protocols/carplay.rs` & `android_auto.rs`: Protocol stage tracking and telemetry counters.
   - `ffi/jni_bridge.rs` & `callbacks.rs`: Thread-safe `Mutex<EngineRuntime>` JNI surface consumed by `com.opendrive.nativebridge.NativeEngine`.

3. **Apple CarPlay Integration (`integrations/carplay/`)**
   - `:carplay-upstream` (`integrations/carplay/upstream/`): `shilapi/xcertplay` (`shared/` library, GPL-3.0), providing iAP2, USB NCM/IPv6/usbmux/Lockdown, AirPlay RTSP/SRP6a/Pair-Verify/ControlCipher, CH341 USB-I2C, Linux `/dev/i2c-N` JNI (`xcertplay_i2c`), Local `.p7b`/`.pk8` & Remote MFi clients, Wi-Fi P2P/LocalOnlyHotspot/Bonjour, `AndroidMediaSink`, `CarPlayTouchMapper`, and `AndroidCarPlayLocationProvider`.
   - `:carplay-adapter` (`integrations/carplay/adapter/`): `CarPlaySessionAdapter`, `CarPlayAdapterConfig`, `CarPlayAdapterState` wrapping `CarPlayController` into a clean reactive Kotlin API with `Surface` and `MotionEvent` bindings.

4. **Android Auto Integration (`integrations/android-auto/`)**
   - `:android-auto-upstream` (`integrations/android-auto/upstream/`): Core AAP protocol protobufs, Conscrypt TLS (`AapSslContext`, `TlsApplicationPump`, `AapTlsWriter`), framing/reassembly (`AapSessionCodec`), USB AOA mode (`UsbAccessoryMode`, `StandardUsbProjectionConnection`), and socket transport (`SocketProjectionConnection`) from `andreknieriem/open-headunit` (AGPL-3.0).
   - `:android-auto-adapter` (`integrations/android-auto/adapter/`): `AndroidAutoSessionAdapter`, `AndroidAutoProtocolRunner`, `AndroidAutoWirelessManager` (BT RFCOMM AA UUID + Wi-Fi Direct / LocalOnlyHotspot + TCP 5288 + NSD), `AndroidAutoVideoRenderer` (MediaCodec H.264/H.265 -> `Surface`), `AndroidAutoAudioPipeline` (`AudioTrack` + `AudioRecord` mic), and `AndroidAutoKeyStore`.

## Threading & Ownership
- Blocking USB/network I/O runs inside dedicated adapter background threads/coroutines (`CarPlayController` executors, `AndroidAutoProtocolRunner` send/poll threads, `AndroidAutoVideoRenderer` HandlerThread).
- UI observes immutable `StateFlow<OpenDriveUiState>` on the main thread; `SurfaceHolder.Callback` pushes `Surface` creation/destruction synchronously to the active adapter.
