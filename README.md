# OpenDrive

Unified Android receiver software for **wired and wireless Apple CarPlay** (powered by `shilapi/xcertplay`) and **wired and wireless Android Auto** (powered by `andreknieriem/open-headunit`), coordinated by a Rust core state & device classification engine.

## Layout

- `app/`: Kotlin + Jetpack Compose Android application (`MainActivity`, `HomeScreen`, `ProjectionScreen`, `SettingsScreen`, `OpenDriveSessionCoordinator`, `OpenDriveService`, USB & Wireless managers).
- `core/`: Rust core library (`libopendrive.so`) with USB/device classification, session finite-state machine, protocol stage tracking, and JNI/CXX FFI.
- `integrations/carplay/`:
  - `upstream/`: `:carplay-upstream` (`shilapi/xcertplay` `shared/` module, commit `1298fb3`, GPL-3.0).
  - `adapter/`: `:carplay-adapter` (`CarPlaySessionAdapter` wrapping `CarPlayController`, `AndroidMediaSink`, wired/wireless & `.p7b`/`.pk8` software auth by default).
- `integrations/android-auto/`:
  - `upstream/`: `:android-auto-upstream` (extracted core AAP protocol, Conscrypt TLS, framing, USB AOA, and transports from `andreknieriem/open-headunit`, commit `320d0f1`, AGPL-3.0).
  - `adapter/`: `:android-auto-adapter` (`AndroidAutoSessionAdapter`, `AndroidAutoProtocolRunner`, `AndroidAutoWirelessManager`, `AndroidAutoVideoRenderer`, `AndroidAutoAudioPipeline`, `AndroidAutoKeyStore`).
- `native/`: C/C++ native build configuration.
- `docs/`: Architecture and protocol documentation.

## Building & Testing

1. **Rust Core Tests & Android Native Libraries (`libopendrive.so`)**
   ```powershell
   cargo test --manifest-path core/Cargo.toml
   cd core; cargo ndk -t arm64-v8a -t armeabi-v7a -t x86_64 -o ../app/src/main/jniLibs build --release
   ```
2. **Android Gradle Unit Tests & Debug APK**
   ```powershell
   .\gradlew.bat testDebugUnitTest :app:assembleDebug
   ```

## Licensing

Original OpenDrive code is licensed under **GNU General Public License v3.0 only (`GPL-3.0-only`)**.
Each integrated upstream module retains its own license and notices (`GPL-3.0` for `xcertplay`, `AGPL-3.0` for `open-headunit`). See `OPEN_SOURCE_ATTRIBUTIONS.md` and `LICENSE`.
