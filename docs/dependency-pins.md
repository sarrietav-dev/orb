# Dependency Pins & Evaluated Versions (Phase 0)

Captured on **2026-12-22** on the target Omarchy host (`Hyprland 0.57.2`, Linux x86_64).

| Component | Version / Tag | Exact Commit / Artifact | License | Notes |
|---|---|---|---|---|
| **Gliff** (`omacom/gliff`) | `v0.5.1` (matches `/usr/bin/gliff-server 0.5.1`) | `fc8cb3bf7e940ac8820ca16efb3735c150283061` | MIT | Unmodified upstream server; fixtures built from exact rev |
| **Hypruse** (`IlyasKhallouki/hypruse`) | `v0.17.0` | `42aef3cb17b412a160f12a76b28019688ab6ce13` | MIT | Pure Python `>=3.11`, deps: `mcp>=1.21.1,<3`; supports Hyprland `0.57.2` Lua IPC |
| **OpenCode** (`@opencode/cli`) | `v2.6.6` | `npm:@opencode/cli@2.6.6` | See upstream | Also note `@opencode/sdk@2.6.6` (Effect 4.1.0); `@opencode-ai/sdk` is `1.19.6` (older) |
| **Claude Code** | `2.1.353` | `/home/sebas/.local/state/omarchy/agent-accounts/bin/claude` | Proprietary | Verified 5/5 `stream-json` + `--tools ""` + `--strict-mcp-config` |
| **Pi** (Omarchy base agent) | `1.10.0` | `/usr/bin/pi` (docs: `/usr/lib/pi-coding-agent/docs/rpc.md`) | MIT | Guaranteed on every Omarchy install; runs `local` via `omarchy-models overlay pi` |
| **Codex CLI** | `0.179.0` | `/home/sebas/.local/state/omarchy/agent-accounts/bin/codex` | Apache-2.0 | `app-server` init verified |
| **ACP agents** (`agy`, `copilot`, `omp`) | `agy 1.6.1`, `copilot 1.0.129`, `omp 19.8.6` | `/usr/bin/agy`, `/usr/bin/copilot`, mise `omp` | Mixed | All 3 + `opencode acp` passed ACP `protocolVersion: 1` `initialize`; `omp` also passed Pi RPC `get_state` |
| **Ollama** (local model runtime) | `0.40.19` | `/usr/bin/ollama` | MIT | Local models `qwen3:4b`, `qwen3-4b-64k:latest` (`tools: true`, `vision: false`) |
| **Evaluated headless candidates** | `cursor-agent 2026.12.15`, `dsh 0.3.0-rc.4`, `crush v1.1.0` | `/usr/bin/*` | Mixed | Inspected CLI flags; see [agent-strategies.md](agent-strategies.md) |
| **Hyprland** (host) | `0.57.2` | `11cbc6c577b84ffb1edf4df3fc5b6128c3ae6947` | BSD-3-Clause | Uses **Lua** IPC config manager (`hl.dispatch(...)`) |
| **Java (Android builds)** | OpenJDK `21.0.2` | `~/.local/share/mise/installs/java/21.0.2` | GPLv2+CE | Pinned in `.mise.toml` (system default is JDK 27) |
| **Host JS/TS runtimes** | Bun `1.5.0`, Node `22.24.0` | Pinned in `.mise.toml` | MIT | Zero-dep spike works on both |
| **Rust (fixture generator)** | `rustc 1.97.1` / `cargo 1.97.1` | Host toolchain | MIT/Apache-2.0 | `minicbor 2.3.1`, `tokio 1.55.0` |
| **Gradle** | `8.13` | Cached local distribution | Apache-2.0 | Android Gradle Plugin `8.8.2`, Kotlin `2.0.21` |
| **Android SDK** | `compileSdk 36`, `targetSdk 36`, `minSdk 31` | `~/Android/Sdk`, AVD `medium_phone` (Android 36) | Apache-2.0 | Emulator only; physical Samsung device pending |
| **Android Compose BOM** | `2024.12.01` | Maven Central / Google | Apache-2.0 | `activity-compose 1.9.3`, `core-ktx 1.15.0` |
| **Android SSH** | `com.hierynomus:sshj:0.39.0` | Maven Central | Apache-2.0 | Paired with `bcprov-jdk18on:1.79` & `bcpkix-jdk18on:1.79` |
| **Coroutines** | `kotlinx-coroutines-android:1.9.0` | Maven Central | Apache-2.0 |  |
