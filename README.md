<p align="center">
  <img src="./icon/OpenDrive.png" alt="OpenDrive Logo" width="140" />
  <br />
  <h1>OpenDrive</h1>
  <p><strong>Android Head-Unit Receiver for Apple CarPlay &amp; Android Auto with Rust Core, Real-Time Concert Hall DSP, and Full Cockpit Customization</strong></p>
</p>

<p align="center">
  <img src="https://img.shields.io/badge/Platform-Android-3DDC84?logo=android&logoColor=white" alt="Platform: Android" />
  <img src="https://img.shields.io/badge/UI-Jetpack%20Compose-4285F4?logo=jetpackcompose&logoColor=white" alt="UI: Jetpack Compose" />
  <img src="https://img.shields.io/badge/Backend-Rust%20%26%20Kotlin-000000?logo=rust&logoColor=white" alt="Backend: Rust & Kotlin" />
  <img src="https://img.shields.io/badge/Projection-CarPlay%20%7C%20Android%20Auto-blue" alt="Projection: CarPlay | Android Auto" />
</p>

<p align="center">
  <a href="#overview">Overview</a> •
  <a href="#features">Features</a> •
  <a href="#repository-structure">Structure</a> •
  <a href="#getting-started">Getting Started</a> •
  <a href="#usage">Usage</a> •
  <a href="#privacy-security--legal">Privacy, Security &amp; Legal</a> •
  <a href="#credits">Credits</a>
</p>

---

## Overview

**OpenDrive** is an Android automotive head-unit receiver application supporting both **Apple CarPlay (AC)** and **Android Auto (AA)** over wired and wireless connections. Coordinated by a **Rust** core state and device-classification engine (`libopendrive.so`) paired with a **Jetpack Compose** Android interface and a real-time Kotlin audio DSP engine, OpenDrive delivers low-latency projection, **HEVC / H.265** video support, customizable cockpit ergonomics (including **Right-Hand Drive layout**), microphone and GPS telemetry uplinks, persistent background sessions on OEM home actions, and a **Concert Hall DSP** effect with automatic voice/call bypass.

---

## Features

### Projection &amp; Connectivity
* **Dual Projection Support:** Unified receiver support for both **Apple CarPlay** and **Android Auto** in a single head-unit application.
* **Wired &amp; Wireless Connections:** Supports both wired USB connections and wireless projection sessions.
* **Wi-Fi Direct (Wi-Fi P2P) &amp; Local Hotspot Support:** Establishes wireless projection links using Wi-Fi P2P, local hotspot, or manual SSID/passphrase configurations.
* **Headunit Server TCP (Android Auto — Self Mode):** Built-in TCP head-unit server (`HEADUNIT_SERVER_TCP`) supporting Android Auto self-mode connections with configurable IP/port and optional Bluetooth MAC wake target.
* **Auto-Connect on USB Attach:** Automatically detects compatible USB attachment and initiates projection.
* **Persistent Background Session (CarPlay OEM Button):** Pressing the CarPlay OEM button returns to the Android head-unit home screen (`ACTION_MAIN` / `CATEGORY_HOME`) rather than OpenDrive's menu, while keeping the CarPlay session alive in the background so reopening OpenDrive immediately resumes the active connection.

### Audio &amp; Concert Hall DSP
* **Concert Hall DSP Effect:** Real-time stereo PCM audio processor modeled on multi-stage concert hall acoustics (pre-shaping parametric EQ, dual 8-line Hadamard FDN concert hall reverbs with allpass diffusion, 10-band post-shaping EQ curve, and transparent peak limiting).
* **Synchronized Main Menu &amp; Settings Controls:** Interactive **Concert Hall** toggle and intensity slider (`0%–100%`) available on both the **Main Menu** (with an upward arrow toggle to collapse/expand the slider) and **Settings**, kept synchronized in real time.
* **Cross-Platform Media Processing:** Applies the Concert Hall DSP effect across both Apple CarPlay and Android Auto media audio streams.
* **Automatic Mic &amp; Call Bypass:** Automatically disables/bypasses the Concert Hall effect whenever the microphone is active (Siri, Gemini/voice assistant prompts, or phone/VoIP calls) while preserving user toggle and intensity preferences, restoring the effect cleanly once voice/call activity ends.
* **CarPlay Microphone Uplink:** Streams head-unit microphone audio upstream to connected Apple CarPlay sessions.
* **Android Auto Microphone Uplink:** Streams head-unit microphone audio upstream to connected Android Auto sessions.

### Video, Display &amp; Cockpit Customization
* **HEVC / H.265 Support:** Supports H.265 (HEVC) video streaming/decoding for both Apple CarPlay and Android Auto.
* **Resolution Options (AC &amp; AA):** Selectable display resolution presets for both Apple CarPlay and Android Auto (including automatic native display detection).
* **Custom Resolution (Apple CarPlay):** Configurable custom width and height resolution dimensions for Apple CarPlay.
* **FPS &amp; Scaling Controls (Apple CarPlay):** Frame rate (`30 FPS` / `60 FPS`) and display scaling (`0.5x–1.0x`) options for Apple CarPlay.
* **Right-Hand Layout Option:** Right-Hand Drive (RHD) cockpit layout option for right-hand steering vehicles.
* **Custom OEM Logo &amp; Label (Apple CarPlay &amp; Android Auto):** Customizable OEM emblem image, brand name, and head-unit model label.
* **Night Mode (Android Auto):** Supports Android Auto night mode theme switching.

### Telemetry &amp; Sensors
* **GPS Location Reporting (Apple CarPlay):** Reports head-unit GPS location telemetry to connected iPhones over Apple CarPlay.

---

## Repository Structure

```text
OpenDrive/
├── app/                           # Android application module (Compose UI, audio/DSP, screens)
├── core/                          # Rust core library (libopendrive.so) & protocol/state engine
├── docs/                          # Architecture and protocol documentation
├── gradle/wrapper/                # Gradle wrapper binaries and configuration
├── icon/                          # Application and UI icons (including OpenDrive.png)
├── integrations/
│   ├── carplay/                   # :carplay-upstream (xcertplay) & :carplay-adapter
│   └── android-auto/              # :android-auto-upstream (open-headunit) & :android-auto-adapter
├── native/                        # C/C++ native build configuration
├── .gitignore                     # Git ignore rules (build outputs, local keys/certs, caches)
├── LICENSE                        # Repository license (GPL-3.0-only)
├── OPEN_SOURCE_ATTRIBUTIONS.md    # Open-source dependencies, commits & licenses
├── README.md                      # Project overview and documentation
├── SAFETY_LIABILITY_WAIVER.md     # Driving & head-unit safety/liability waiver
├── SECURITY.md                    # Security notes & vulnerability reporting
├── TRADEMARK_DISCLAIMER.md        # Trademark & non-affiliation notice
├── build.gradle.kts               # Root Gradle build script
├── gradle.properties              # Gradle properties
├── gradlew                        # Unix Gradle wrapper script
├── gradlew.bat                    # Windows Gradle wrapper script
└── settings.gradle.kts            # Gradle multi-module settings

```

---

## Getting Started

### Prerequisites

* **Android SDK & NDK:** Android SDK (`minSdk 26`, `targetSdk 35`, `compileSdk 37`) and Android NDK (`28.2.13676358`) with **JDK 17**
* **Rust Toolchain:** `rustup`, `cargo`, and `cargo-ndk` with Android targets (`arm64-v8a`, `armeabi-v7a`, `x86_64`)
* **Hardware / Test Setup:** Android head unit or test device, USB cable for wired/USB-attach testing, and an iPhone (CarPlay) and/or Android phone (Android Auto)

### Building & Testing

1. **Clone the repository:**
```bash
git clone [https://github.com/aspxcts777/OpenDrive.git](https://github.com/aspxcts777/OpenDrive.git)
cd OpenDrive

```


2. **Supply Local Certificates & Keys (for source builds):**
Private keys and certificates are excluded from Git via `.gitignore`. Place your CarPlay `.p7b`/`.pk8` and Android Auto TLS certificate/key files in your local assets directory before building, or import them at runtime inside **Settings**.
3. **Run Rust Core Tests & Build Native Libraries (`libopendrive.so`):**
```bash
cargo test --manifest-path core/Cargo.toml
cd core && cargo ndk -t arm64-v8a -t armeabi-v7a -t x86_64 -o ../app/src/main/jniLibs build --release

```


4. **Run Android Unit Tests & Build Debug APK:**
```bash
./gradlew testDebugUnitTest :app:assembleDebug

```



---

## Usage

* **Concert Hall DSP:** Toggle **Concert Hall** and adjust the intensity slider from the **Main Menu** (use the upward arrow button to collapse/expand the slider) or from **Settings**. Controls stay synchronized and automatically bypass while the microphone or a call is active.
* **CarPlay OEM Button:** Press the OEM button during CarPlay to return to the Android head-unit home screen while keeping the CarPlay projection session active in the background. Reopen OpenDrive to jump right back in.
* **Display, Transport & Cockpit Options:** Configure CarPlay/Android Auto resolutions, CarPlay custom resolution/FPS/scaling, right-hand layout, CarPlay OEM logo/label, Android Auto night mode, wired/wireless connection modes, Wi-Fi P2P / local hotspot, USB auto-connect, and Android Auto TCP self-mode in **Settings**.
* **Return to Settings During Projection:** Swipe down with 3 fingers during an active projection session to return to **Settings**.

---

## Privacy, Security & Legal

* **License:** Original OpenDrive code is licensed under **GNU General Public License v3.0 only (`GPL-3.0-only`)** — see [`LICENSE`](./LICENSE).
* **Privacy & Local Processing:** Audio DSP, video decoding, projection handling, and preferences run locally on device without web cookies or external analytics. Microphone and GPS access are used only for active projection uplinks, GPS reporting, and mic/call DSP bypass. Local keys and certificates are excluded via `.gitignore`. Offline notices are also built into **Settings → Legal, Privacy & Credits**.
* **AI Development Disclosure:** Portions of OpenDrive's codebase, refactoring, DSP tuning, unit tests, and documentation were developed with AI assistance (ai-assisted), with architecture, hardware integration, testing, and final code review directed and verified by the human maintainer. The app itself runs locally without bundled cloud LLM inference.
* **Security:** See [`SECURITY.md`](./SECURITY.md) for vulnerability reporting and security guidance.
* **Safety:** See [`SAFETY_LIABILITY_WAIVER.md`](./SAFETY_LIABILITY_WAIVER.md). Use responsibly and comply with all applicable traffic and driving safety laws—avoid adjusting head-unit settings while driving.
* **Trademarks & Non-Affiliation:** See [`TRADEMARK_DISCLAIMER.md`](./TRADEMARK_DISCLAIMER.md). OpenDrive is an independent project and is **not** affiliated with, endorsed by, or sponsored by **Apple Inc.** or **Google LLC**.

---

## Credits

* **[`xcertplay`](https://github.com/shilapi/xcertplay)** (commit `1298fb3`, tag `1.4.2`, `GPL-3.0`) & **[`DiPlay`](https://github.com/shihabal3amri/DiPlay)** (`shared/` module, commit `bf1238ee`, `GPL-3.0`) — Apple CarPlay protocol/session, wireless bring-up, Bonjour probing, and USB/Bluetooth transport reference (`integrations/carplay/`).
* **[`open-headunit`](https://github.com/andreknieriem/open-headunit)** (commit `320d0f1`, `AGPL-3.0`) & **[`DiAuto`](https://github.com/shihabal3amri/DiAuto)** (commit `e11553c9`, `AGPL-3.0`) — Android Auto AAP protocol, framing, USB AOA, Conscrypt TLS transport, and WPP/Bluetooth handshake reference (`integrations/android-auto/`).
* **Open-Source Attributions:** See [`OPEN_SOURCE_ATTRIBUTIONS.md`](./OPEN_SOURCE_ATTRIBUTIONS.md) for complete upstream details, modifications, combined-work licensing notes, and third-party dependencies.
