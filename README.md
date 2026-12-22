# Orb — Voice-First Remote Omarchy Desktop

Working repository for **Orb**, a native Android application that displays an Omarchy/Hyprland desktop and operates it primarily through spoken instructions backed by OpenCode on the host.

## Status: Phase 0 — Technical Validation Spikes

This repository currently implements **Phase 0 only**: validating assumptions against Gliff, OpenCode, Hypruse/Omarchy, and Android before building Phase 1+ production UI.

## Layout

- `android/` — Phase 0 Android project (`gliff-client` codec/decoder/SSH spikes, `app` IME + video surface spike)
- `host/` — Phase 0 TypeScript OpenCode v2.6.6 & MCP test server spike
- `protocol/` — Verified wire contracts and cross-language fixtures (`protocol/fixtures/gliff/`)
- `tests/` — Rust Gliff fixture generator & live capture tool (`tests/gliff-fixtures/`), Omarchy focus/input spike (`tests/spikes/`)
- `scripts/` — Helper scripts (Phase 1+ installer/doctor)
- `docs/` — Compatibility report, architectural decisions, dependency pins, and spike artifacts
