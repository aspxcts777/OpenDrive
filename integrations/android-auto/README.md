# Android Auto Integration

Android Auto receiver integration backed by `andreknieriem/open-headunit` (`commit 320d0f1`, AGPL-3.0).

- `upstream/` (`:android-auto-upstream`): Imported `open-headunit` AAP protobufs, message framing/serialization, TLS/SSL handshake and session codec, USB AOA/socket projection transports, `LICENSE`, and `COPYRIGHT_MICHAEL_REID_GPLv3AFFERO.txt`.
- `adapter/` (`:android-auto-adapter`): OpenDrive integration boundary (`AndroidAutoAdapterConfig`, `AndroidAutoSessionAdapter`, protocol runner, `MediaCodec` video renderer, `AudioTrack`/`AudioRecord` audio pipeline, runtime/imported keystore, and BT/Wi-Fi wireless manager) bridging AAP sessions to `:app` and the Rust `NativeEngine`.

Keep upstream license and copyright notices intact alongside all imported source files; the root OpenDrive GPL-3.0-only notice does not replace them. See [OPEN_SOURCE_ATTRIBUTIONS.md](../../OPEN_SOURCE_ATTRIBUTIONS.md) for revision and modification details.
