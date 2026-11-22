# OpenDrive

Starter repository scaffold for a unified Android projection receiver research project.

## Status

This is a structural starter scaffold, not a working CarPlay or Android Auto receiver.
Protocol adapters, authentication, USB transport, wireless transport, rendering, and
upstream repository integration still need to be implemented and reviewed.

## Layout

- `app/`: Kotlin Android application.
- `core/`: Rust core library and JNI/CXX boundary.
- `integrations/`: isolated upstream projects and adapter boundaries.
- `native/`: C/C++ wrappers and native build files.
- `docs/`: architecture and protocol research notes.

## Licensing

Original OpenDrive project code is licensed under **GNU General Public License
v3.0 only (GPL-3.0-only)**. See the full text in `LICENSE`.

This does not relicense third-party code. Each upstream project and dependency
retains its own licence and notices. Before importing, modifying, linking, or
distributing any upstream component, record its exact commit, inspect its
licence and dependency notices, and assess the obligations for the combined
work. See `OPEN_SOURCE_ATTRIBUTIONS.md`.

SPDX identifier for original OpenDrive code: `GPL-3.0-only`.

## Build status

The files in this scaffold are starting points only. The Gradle and Cargo
configuration must be aligned with the installed Android Gradle Plugin, SDK,
NDK, Rust toolchain, and upstream build requirements before a successful build
can be expected.
