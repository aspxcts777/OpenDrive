# Open-source attributions

This project integrates third-party open-source projects in isolated upstream modules under `integrations/`, preserving their original copyright notices and licences.

## xcertplay
- Upstream: https://github.com/shilapi/xcertplay
- Exact Commit Used: `1298fb3` (tag `1.4.2`)
- Location: `integrations/carplay/upstream/`
- License: GNU General Public License v3.0 (`integrations/carplay/upstream/LICENSE`)
- Modifications:
  - Converted `shared/build.gradle` to `build.gradle.kts` targeting AGP `8.13.2` / `minSdk 29` / `compileSdk 37` / `NDK 28.2.13676358`.
  - Adapted `RemoteMfiAuthenticationClientTest.kt` to use a `java.net.ServerSocket` test server instead of `com.sun.net.httpserver.HttpServer` for AGP 8.13 unit-test classpath compatibility.

## OpenHeadunit
- Upstream: https://github.com/andreknieriem/open-headunit
- Exact Commit Used: `320d0f1`
- Location: `integrations/android-auto/upstream/`
- License: GNU Affero General Public License v3.0 (`integrations/android-auto/upstream/LICENSE` and `integrations/android-auto/upstream/COPYRIGHT_MICHAEL_REID_GPLv3AFFERO.txt`)
- Modifications:
  - Extracted the core AAP protocol protobufs, TLS/Conscrypt engine, framing/reassembly, USB AOA switch, and socket/USB projection transports into a standalone Android library module (`:android-auto-upstream`) without UI, vendor-specific headunit hacks, or bundled static private keys.
  - Added `AapSessionCodec.kt` as a public protocol framing/TLS facade for `:android-auto-adapter`.
  - Updated `SingleKeyKeyManager.kt` to load user-imported certificates/keys or runtime-generated keys via `AndroidAutoKeyStore`.

## Combined Work & Licensing Notes
- Original OpenDrive code is licensed under `GPL-3.0-only` (see `LICENSE`).
- Under GPL-3.0 Section 13 and AGPL-3.0 Section 13, combining `GPL-3.0` (`xcertplay` / OpenDrive) and `AGPL-3.0` (`open-headunit`) components triggers AGPL-3.0 Section 13 obligations for the combined work if distributed/conveyed with remote network interaction.
- Key dependencies:
  - `org.bouncycastle:bcprov-jdk18on:1.79` & `bcpkix-jdk18on:1.79` (MIT/Bouncy Castle License)
  - `com.plasmoverse:concentus:1.0.0` (BSD-style / Opus)
  - `org.conscrypt:conscrypt-android:2.6.1` (Apache-2.0)
  - `com.google.protobuf:protobuf-java:3.25.5` (BSD-3-Clause)
  - `androidx.car.app`, `androidx.media3`, `androidx.compose.*` (Apache-2.0)
  - Rust crates: `jni` (MIT/Apache-2.0), `cxx` (MIT/Apache-2.0)
