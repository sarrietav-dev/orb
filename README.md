# Orb — Voice-First Remote Omarchy Desktop

Working repository for **Orb**, a native Android application that displays an Omarchy/Hyprland desktop and operates it primarily through spoken instructions backed by OpenCode on the host.

## Status: Phase 0 Complete — Ready for Review

Phase 0 technical validation spikes are complete. **Do not start Phase 1+ until the findings and open decisions in the compatibility report are reviewed.**

Key documents:
- [Phase 0 Compatibility Report (2026-12-22)](docs/phase-0-compatibility-report-2026-12-22.md)
- [Multi-Agent Discovery & Strategies (Omarchy)](docs/agent-strategies.md)
- [Architectural Decisions (ADRs)](docs/architectural-decisions.md)
- [Dependency Pins](docs/dependency-pins.md)
- [OpenCode v2.6.6 Contract](protocol/opencode-v2.6.6-contract.md)

## Layout

- `android/` — Phase 0 Android project (`:gliff-client` framing/CBOR/key mapper/MediaCodec/SSHJ spikes, `:app` IME + `SurfaceView` + orb overlay spike)
- `host/` — Phase 0 TypeScript OpenCode `v2.6.6` & MCP test server spikes
- `protocol/` — Verified wire contracts and cross-language fixtures (`protocol/fixtures/gliff/`)
- `tests/` — Rust Gliff fixture generator & live capture tool (`tests/gliff-fixtures/`), Omarchy focus/input spike (`tests/spikes/omarchy-focus-input-spike.py`), ephemeral `sshd` Android test runner (`tests/spikes/run-android-ssh-test.sh`)
- `docs/` — Compatibility report, ADRs, dependency pins, and empirical JSON artifacts

Exact reproduction commands are listed in [docs/phase-0-compatibility-report-2026-12-22.md](docs/phase-0-compatibility-report-2026-12-22.md#exact-reproduction-commands).
