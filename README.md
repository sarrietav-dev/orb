# Orb — Voice-First Remote Omarchy Desktop

Native Android client + **Rust** host server for viewing and operating an Omarchy/Hyprland desktop remotely over SSH (LAN or Tailscale) — screen-first, voice-first, zero cloud relay.

## Status

| Phase | Pull Request | Highlights |
|---|---|---|
| Phase 0 | — | Validated Gliff `v0.5.1`, OpenCode `v2.6.6`, Hypruse `v0.17.0`, Omarchy focus/Unicode, Android 36 `MediaCodec`/SSHJ/IME, and 20 Omarchy AI agents |
| Phase 1 | [PR #1](https://github.com/sarrietav-dev/orb/pull/1) | Rust host foundation (`orb-protocol`, `orb-host`, `orbctl`), Android SSH+Gliff Single420 viewer, `TextureView`, `SpsVuiPatcher` (fixes idle GPU H.264 DPB black screen) |
| Phase 2 | [PR #2](https://github.com/sarrietav-dev/orb/pull/2) | `orb-tools` focus observer & safe Wayland `wtype` Unicode injection (XWayland non-ASCII guard), direct-touch/trackpad gestures, pinch latching, focus-aware IME, sticky modifier strip + `F1–F12`/chords, BT keyboard passthrough |
| Phase 3 | [PR #3](https://github.com/sarrietav-dev/orb/pull/3) | `orb-policy` (lease generations, bound approvals, mode `0600` redacted SQLite journal), `orb-agents` (Claude, OpenCode, ACP, Pi, Codex), `orbctl mcp-desktop`, `orbctl stop`, 5s disconnect watchdog, Android `VoiceCaptureController`, `OrbOverlay`, approvals & takeover banner |

> **Verification scope**: Verified live on Android 36 emulator (`medium_phone`) + Omarchy host (Hyprland `0.57.2`, `gliff-server 0.5.1`, real `ClaudeBackend` + `orbctl mcp-desktop`). Physical Samsung phone + microphone + cross-network Tailscale validation is ready for you to test.

## Debug APK (Ready to Sideload)

- Path: `android/app/build/outputs/apk/debug/app-debug.apk` (`45 MB`)
- SHA-256: `a0f0e1f6480847ac825c4d579497886fb6a1827271eab90edd0240f0f452a521`

## Setup on Omarchy Host

```bash
# Build & install orb-host / orbctl + systemd user unit
./scripts/install-host.sh

# Check Hyprland, Gliff, wtype, grim, AT-SPI, and detected agents
orbctl doctor

# Emergency stop any running Orb agent task locally
orbctl stop
```

### Supported Agents & Auto-Discovery
`orb-host` automatically discovers your active Omarchy agent (`~/.config/omarchy/defaults/agent`) and installed CLIs across 5 protocol strategies (`claude`, `opencode`, `acp`, `pi`, `codex`), plus Ollama as a local runtime routed via `omp`/`pi`/`opencode`. Override explicitly with `orb-host --agent <id>`. See [docs/agent-strategies.md](docs/agent-strategies.md).

## Connecting a Physical Samsung Phone Over Tailscale

1. **Install APK** (USB debugging or transfer file):
   ```bash
   adb install android/app/build/outputs/apk/debug/app-debug.apk
   ```
2. **Ensure both devices are on your Tailscale tailnet** and note your host's MagicDNS name (e.g. `omarchy.tailnet.ts.net`).
3. **Copy your host SSH public key fingerprint** (to verify on first connect):
   ```bash
   ssh-keygen -lf /etc/ssh/ssh_host_ed25519_key.pub -E sha256
   ```
4. **Create a dedicated Ed25519 client key** for Orb (do not reuse your primary personal key), add its `.pub` to `~/.ssh/authorized_keys` (optionally restricted to `orbctl rpc --stdio` and `gliff-server --stdio*`), and paste the OpenSSH PEM private key into Orb's **Add Computer** screen.
5. Tap **Verify Host Key & Connect**, confirm the displayed `SHA256:...` fingerprint matches step 3, and tap **Trust & Connect**. Orb strictly refuses future connections if the host key ever changes.

## Repository Layout

- `android/` — Kotlin/Compose Android app (`:gliff-client`, `:control-client`, `:app`)
- `host/` — Rust Cargo workspace (`orb-protocol`, `orb-tools`, `orb-policy`, `orb-agents`, `orb-host`, `orbctl`)
- `scripts/` — `install-host.sh`, `uninstall-host.sh`, `doctor.sh`, `orb-host.service`
- `docs/` — [Phase 0 report](docs/phase-0-compatibility-report-2026-12-22.md), [ADRs](docs/architectural-decisions.md), [agent strategies](docs/agent-strategies.md), [dependency pins](docs/dependency-pins.md), empirical JSON artifacts & phase screenshots/GIFs (`docs/media/phase-{1,2,3}/`)
- `tests/` — Phase 1/2/3 live emulator verification harnesses (`tests/spikes/verify-phase{1,2,3}-emulator.sh`) & Gliff wire fixtures
