# Open-source attributions

This project integrates third-party open-source projects in isolated upstream modules under `integrations/`, preserving their original copyright notices and licences.

## xcertplay / DiPlay
- Upstreams:
  - https://github.com/shilapi/xcertplay (Exact Commit Used: `1298fb3`, tag `1.4.2`)
  - https://github.com/shihabal3amri/DiPlay (Exact Commit Used: `bf1238ee49dde1f23dd0b8ced1f46893107095f8`, `shared/` library module only)
- Location: `integrations/carplay/upstream/`
- License: GNU General Public License v3.0 (`integrations/carplay/upstream/LICENSE`)
- Modifications:
  - Converted `shared/build.gradle` to `build.gradle.kts` targeting AGP `8.13.2` / `minSdk 29` / `compileSdk 37` / `NDK 28.2.13676358`.
  - Adapted `RemoteMfiAuthenticationClientTest.kt` to use a `java.net.ServerSocket` test server instead of `com.sun.net.httpserver.HttpServer` for AGP 8.13 unit-test classpath compatibility.
  - Integrated `DiPlay/shared` (`GPL-3.0`) CarPlay wireless bring-up, Bluetooth link/radio verification, JmDNS (`org.jmdns:jmdns:3.6.3`) Bonjour probing, Wi-Fi P2P/LOHS band selection and recovery, IPv6/NCM bridging, USB configuration selection, and session health watchdogs (`CarPlayController`, `WifiP2pGroupManager`, `LocalOnlyHotspotManager`, `CarPlayBonjour`, `IphoneUsbHost`, `Iap2WirelessControlClient`), customized for 2.4 GHz-only head units and preserving OpenDrive's Concert Hall DSP and local `.p7b`/`.pk8` MFi auth.

## OpenHeadunit / DiAuto
- Upstreams:
  - https://github.com/andreknieriem/open-headunit (Exact Commit Used: `320d0f1`)
  - https://github.com/shihabal3amri/DiAuto (Exact Commit Used: `e11553c9143ea4b63a3edfe9f2b717635fd22fac`)
- Location: `integrations/android-auto/upstream/` and `integrations/android-auto/adapter/`
- License: GNU Affero General Public License v3.0 (`integrations/android-auto/upstream/LICENSE` and `integrations/android-auto/upstream/COPYRIGHT_MICHAEL_REID_GPLv3AFFERO.txt`)
- Modifications:
  - Extracted the core AAP protocol protobufs, TLS/Conscrypt engine, framing/reassembly, USB AOA switch, and socket/USB projection transports into a standalone Android library module (`:android-auto-upstream`) without UI, vendor-specific headunit hacks, or bundled static private keys.
  - Added `AapSessionCodec.kt` as a public protocol framing/TLS facade for `:android-auto-adapter`.
  - Updated `SingleKeyKeyManager.kt` to load user-imported certificates/keys or runtime-generated keys via `AndroidAutoKeyStore`.
  - Integrated `DiAuto` (`AGPL-3.0`) wireless/Bluetooth handshake policies and reliability fixes (`WppHandshakeSession`, `WppFraming`, `BluetoothWakePolicy`, `HandsFreeWakeEscalationPolicy`, `NativeHandoffPolicy`, `NativeCredentialsPolicy`, `NativeGroupFrequencyPolicy`, `SoftApNetworkPolicy`, `SoftApBssidPolicy`, `LocalHotspotPolicy`, `P2pInterfaceBssid`, `P2pSessionOwnership`, `UsbPermissionThrottle`, persistent `AapSslContext` session caching, HFP-AG/HSP-AG wake poke, and HFP AT responder), omitting BYD DiLink HUD/cluster/Shizuku components.

## Combined Work & Licensing Notes
- Original OpenDrive code is licensed under `GPL-3.0-only` (see `LICENSE`).
- Under GPL-3.0 Section 13 and AGPL-3.0 Section 13, combining `GPL-3.0` (`xcertplay` / OpenDrive) and `AGPL-3.0` (`open-headunit`) components triggers AGPL-3.0 Section 13 obligations for the combined work if distributed/conveyed with remote network interaction.
- Key dependencies:
  - `org.bouncycastle:bcprov-jdk18on:1.79` & `bcpkix-jdk18on:1.79` (MIT/Bouncy Castle License)
  - `com.plasmoverse:concentus:1.0.0` (BSD-style / Opus)
  - `org.conscrypt:conscrypt-android:2.6.1` (Apache-2.0)
  - `com.google.protobuf:protobuf-java:3.25.5` (BSD-3-Clause)
  - `org.jmdns:jmdns:3.6.3` (Apache-2.0)
  - `androidx.car.app`, `androidx.media3`, `androidx.compose.*` (Apache-2.0)
  - Rust crates: `jni` (MIT/Apache-2.0), `cxx` (MIT/Apache-2.0)
