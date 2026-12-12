# Security Policy

## Reporting a Vulnerability
Please do **not** open public GitHub issues for security vulnerabilities (especially issues involving authentication, key/certificate handling, network/TCP listeners, or arbitrary code execution).

Instead, report security issues privately via GitHub Security Advisories (or directly to the repository maintainer), including:
* A clear description of the vulnerability and affected component (`app/`, `core/`, `integrations/carplay/`, `integrations/android-auto/`, or `native/`)
* Steps to reproduce or a proof of concept (without harming third parties)
* Potential impact and any suggested remediation

## Keys, Certificates & Local Secrets
* **Never Commit Secrets:** Do **not** commit private keys, signing keys, `.pk8`/`.p7b` credential files, passwords, tokens, or device-specific certificates to Git. Ensure local credential and build output paths remain ignored in `.gitignore`.
* **Runtime / Local Storage:** Load any required authentication or test material strictly from local device storage at runtime on trusted hardware, and protect device storage appropriately.

## Network & Transport Exposure
* **Local / Hotspot / TCP Listeners:** Wireless projection, Wi-Fi P2P, local hotspot modes, and TCP head-unit servers listen on network interfaces. Avoid exposing head-unit ports or debug interfaces to untrusted public networks.
* **Permissions:** Grant only the Android permissions required for the features you use (such as microphone, location, USB, Bluetooth, and Wi-Fi).

## Supported Versions
Because OpenDrive is actively evolving, security fixes and updates apply to the latest commit on the main development branch rather than older snapshots.