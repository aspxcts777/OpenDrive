# CarPlay Integration

Apple CarPlay receiver integration backed by `shilapi/xcertplay` (`commit 1298fb3`, GPL-3.0).

- `upstream/` (`:carplay-upstream`): Imported `xcertplay` shared runtime, protocol stack, `.p7b`/`.pk8` local and optional remote/CH341/I2C authentication clients, USB/AirPlay media sink, and `LICENSE`.
- `adapter/` (`:carplay-adapter`): OpenDrive integration boundary (`CarPlayAdapterConfig`, `CarPlaySessionAdapter`) defaulting to software `.p7b` + `.pk8` CarPlay authentication (no MFi hardware required) and bridging upstream CarPlay events and stages to `:app` and the Rust `NativeEngine`.

Keep upstream license and copyright notices (`upstream/LICENSE`) intact alongside all imported source files; the root OpenDrive GPL-3.0-only notice does not replace them. See [OPEN_SOURCE_ATTRIBUTIONS.md](../../OPEN_SOURCE_ATTRIBUTIONS.md) for revision and modification details.
