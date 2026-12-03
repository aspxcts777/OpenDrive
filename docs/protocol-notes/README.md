# Protocol Notes

## Apple CarPlay (Wired & Wireless via xcertplay)
- **Wired USB**: Apple device (`0x05AC`) enumerated via Android USB Host -> USB role/NCM configuration -> IPv6 over NCM (`CarPlayVpnService` / `Ipv6NcmBridge`) + iAP2 / Lockdown -> AirPlay RTSP (`7000`), SRP6a Pair-Setup, Ed25519/Curve25519 Pair-Verify, ChaCha20-Poly1305 encrypted media/control, H.264/H.265 `MediaCodec` video, multi-channel `AudioTrack`, HID multitouch, and `AudioRecord` microphone uplink.
- **Wireless**: Bluetooth RFCOMM + iAP2 `WirelessCarPlay` handoff -> Wi-Fi P2P / LocalOnlyHotspot / Manual AP + mDNS Bonjour -> AirPlay CarPlay session.
- **CarPlay Authentication (`.p7b` + `.pk8`)**: Automatically detects DER PKCS#7 (`.p7b`) and unencrypted DER PKCS#8 (`.pk8`) files bundled in `app/src/main/assets/mfi/`, placed in the app's `carplay/` folder, or chosen via Settings (`OpenDocument`). No MFi hardware option is exposed in OpenDrive settings.

## Android Auto (Wired & Wireless via open-headunit)
- **Wired USB (AOA)**: Android device enumerated via Android USB Host -> `UsbAccessoryMode` sends `ACC_REQ_GET_PROTOCOL` (51), `ACC_REQ_SEND_STRING` (52), `ACC_REQ_START` (53) -> device re-enumerates as `0x18D1:0x2D00..0x2D05` -> bulk IN/OUT endpoints carry AAP frames.
- **Wireless Native**: Head unit starts TCP projection server on port `5288` + NSD `_aawireless._tcp`, brings up Wi-Fi Direct group or LocalOnlyHotspot, and runs WPP over Bluetooth RFCOMM UUID `4de17a00-52cb-11e6-bdf4-0800200c9a66` (`WifiStartRequest`, `WifiVersionRequest`, `WifiInfoResponse`, `WifiConnectStatus`).
- **Headunit Server TCP**: Connects directly to phone developer Headunit Server (`<ip>:5277`).
- **AAP Session**: Cleartext GAL Version Request/Response -> Conscrypt TLS handshake (`AapSslContext`) -> `AuthComplete` -> Encrypted `ServiceDiscoveryResponse` -> Channel Open (`VID`, `AUD`, `AU1`, `AU2`, `MIC`, `INP`, `SEN`, `BTH`, `MPB`) -> MediaCodec H.264/H.265 video, PCM `AudioTrack`, `AudioRecord` 16 kHz mono mic, and Touch/Key/Sensor events.

No proprietary private keys, pairing secrets, or MFi certificates are bundled in original OpenDrive source.
