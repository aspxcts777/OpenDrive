<p align="center">
  <img src="./icon/OpenDrive.png" alt="OpenDrive Logo" width="140" />
  <br />
  <h1>OpenDrive</h1>
  <p><strong>Android Head-Unit Receiver for Apple CarPlay &amp; Android Auto with Rust/Native Backend, Real-Time Concert Hall DSP, and Full Cockpit Customization</strong></p>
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

**OpenDrive** is an Android automotive head-unit receiver application supporting both **Apple CarPlay (AC)** and **Android Auto (AA)** over wired and wireless connections. Built with a Jetpack Compose Android interface, native/Rust backend components, and a real-time Kotlin audio DSP engine, OpenDrive provides low-latency projection, **HEVC / H.265** video support, customizable cockpit ergonomics (including **Right-Hand Drive layout**), microphone and GPS telemetry uplinks, persistent background sessions on OEM home actions, and a **Concert Hall DSP** effect with automatic voice/call bypass.

---

## Features

### Projection &amp; Connectivity
* **Dual Projection Support:** Full receiver support for both **Apple CarPlay** and **Android Auto** in a single head-unit application.
* **Wired &amp; Wireless Connections:** Supports both wired USB connections and wireless projection sessions.
* **Wi-Fi Direct (Wi-Fi P2P) &amp; Local Hotspot Support:** Establishes wireless projection links using Wi-Fi P2P or a local hotspot.
* **Headunit Server TCP (Android Auto — Self Mode):** Built-in TCP head-unit server supporting Android Auto self-mode connections.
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
* **Resolution Options (AC &amp; AA):** Selectable display resolution options for both Apple CarPlay and Android Auto.
* **Custom Resolution (Apple CarPlay):** Configurable custom resolution dimensions for Apple CarPlay.
* **FPS &amp; Scaling Controls (Apple CarPlay):** Frame rate (FPS) and display scaling options for Apple CarPlay.
* **Right-Hand Layout Option:** Right-Hand Drive (RHD) cockpit layout option for right-hand steering vehicles.
* **Custom OEM Logo &amp; Label (Apple CarPlay):** Customizable OEM logo/icon and display label for Apple CarPlay.
* **Night Mode (Android Auto):** Supports Android Auto night mode behavior.

### Telemetry &amp; Sensors
* **GPS Location Reporting (Apple CarPlay):** Reports head-unit GPS location data to connected iPhones over Apple CarPlay.

---

## Repository Structure

```text
OpenDrive/
├── app/                           # Android application module (Compose UI, audio/DSP, screens)
├── core/                          # Core shared logic, models, and state
├── docs/                          # Additional project documentation and notes
├── gradle/wrapper/                # Gradle wrapper binaries and configuration
├── icon/                          # Application and UI icons (place/verify logo asset here)
├── integrations/                  # Platform / protocol / external integration modules
├── native/                        # Native / Rust backend code and build integration
├── .gitignore                     # Git ignore rules (build outputs, local keys/certs, caches)
├── build.gradle.kts               # Root Gradle build script
├── gradle.properties              # Gradle properties
├── gradlew / gradlew.bat          # Gradle wrapper scripts
├── settings.gradle.kts            # Gradle multi-module settings
├── CONTRIBUTING.md                # Contribution guidelines
├── DATA_DELETION.md               # Data handling & deletion details
├── LICENSE                        # Repository license
├── OPEN_SOURCE_ATTRIBUTIONS.md    # Open-source dependencies & attributions
├── PRIVACY_POLICY.md              # Privacy policy
├── SAFETY_LIABILITY_WAIVER.md     # Driving & head-unit safety/liability waiver
├── SECURITY.md                    # Security notes & vulnerability reporting
├── SUPPORT.md                     # Support & troubleshooting guidance
├── TERMS_OF_SERVICE.md            # Terms of service
├── TRADEMARK_DISCLAIMER.md        # Trademark & non-affiliation notice
└── README.md                      # Project overview and documentation
