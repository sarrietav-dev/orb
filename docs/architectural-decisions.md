# Architectural Decisions (Phase 0)

All decisions below are grounded in empirical Phase 0 evidence captured on **2026-12-22**.

## ADR-001: Keep Upstream `gliff-server` Unmodified (`v0.5.1`) and Decode In-Band Annex-B Single420 on Android `MediaCodec`
- **Decision**: Target unmodified `/usr/bin/gliff-server 0.5.1` (`fc8cb3bf7e940ac8820ca16efb3735c150283061`) over `--stdio --low-bandwidth` using a pure-Kotlin CBOR/framing client (`GliffFrameCodec`, `GliffCborCodec`) and native `MediaCodec` (`video/avc`) rendering to a `Surface`.
- **Evidence**:
  - Live captures against `HDMI-A-1` (`1920x1080`) succeeded for both `--video gpu` (VA-API High Profile L5.1, single slice, 1904x1072, `scale_milli=992`) and `--video cpu` (OpenH264 Constrained Baseline L4.0, 4 slices, 1904x1072, `scale_milli=992`).
  - `StreamConfig.extradata` is **0 bytes** in both modes; SPS (NAL 7) and PPS (NAL 8) arrive in-band before every IDR with 4-byte Annex-B start codes.
  - Both live streams decoded cleanly on Android 36 `medium_phone` `MediaCodec` (`GliffAvcDecoderAndroidTest`), including sequence-gap detection triggering `RequestKeyframe`.
- **Consequences**: Client must extract SPS/PPS from the first IDR access unit before configuring `MediaCodec`, submit multi-slice frames as one access unit, and drain output buffers while retrying `dequeueInputBuffer` during startup/keyframe bursts. Pointer coordinate mapping must use `scale_milli` (e.g., `992`) rather than assuming `stream_width == output_width`.
- **Phase 1 Addendum (SPS VUI Zero-Reorder Patch)**: `gliff-server 0.5.1` GPU mode (VA-API High Profile L5.1) emits SPS NALs with `vui_parameters_present_flag = 0`. Per H.264 Annex E, Android `MediaCodec` decoders (`c2.goldfish.h264.decoder` and mobile hardware decoders) therefore default to `output.delay.value = 8`, trapping frames 0–7 in the DPB on idle damage-driven desktops and producing a black screen. `SpsVuiPatcher` injects minimal VUI bitstream restrictions (`max_num_reorder_frames = 0`, `max_dec_frame_buffering = max(1, max_num_ref_frames)`) on the client when `vui_parameters_present_flag == 0` so frame 0 renders immediately (CPU OpenH264 streams already carry VUI and pass through unchanged).

## ADR-002: Use SSHJ `0.39.0` with Replaced `bcprov-jdk18on:1.79` Provider and Strict SHA-256 Pinning
- **Decision**: Use `com.hierynomus:sshj:0.39.0` with `org.bouncycastle:bcprov-jdk18on:1.79` installed at security provider position 1 (removing Android's stripped system `BC` provider) and `SecurityUtils.setRegisterBouncyCastle(false)`. Enforce strict SHA-256 host-key pinning via `PinnedHostKeyVerifier`. Run two concurrent `exec` channels over the shared SSH connection (Gliff binary stream + Orb JSONL control stream).
- **Evidence**: **Verified** on Android 36 ART (`medium_phone` emulator) against an ephemeral unprivileged OpenSSH `sshd` forwarded over `adb reverse` (`SshDualChannelAndroidTest`: `OK (1 test)` in `0.949s`). Wrong host-key fingerprint was rejected at `[preauth]`; valid pinned Ed25519 key connected and sustained two concurrent `exec` channels with independent flow control (500-chunk throttled stream channel intact while 5 ping/pong exchanges completed unblocked on control channel).
- **Consequences**: Never rely on Android's bundled `BC` provider or permissive host-key verification. Any changed host key fails with `TransportException`.

## ADR-003: Integrate OpenCode `v2.6.6` via Thin Loopback HTTP/SSE Adapter (Not `@opencode-ai/sdk` or TUI Scraping)
- **Decision**: Run OpenCode `v2.6.6` isolated (`OPENCODE_CONFIG_DIR`) via `opencode serve --hostname 127.0.0.1 --port <ephemeral>` with HTTP Basic Auth (`opencode:<server password>`), accessed through a thin typed HTTP/SSE client against the verified `/openapi.json` contract (`protocol/opencode-v2.6.6-contract.md`).
- **Evidence**:
  - `@opencode-ai/sdk` (`1.19.6`) predates `v2.6.6`'s `/api/*` contract; `@opencode/sdk@2.6.6` pulls Effect `4.1.0` in-process.
  - Verified live: `POST /api/session` (with per-session `Permission.Rule[]`), `POST /api/session/{id}/prompt`, `POST /api/session/{id}/interrupt` (**3 ms** ack, `session.execution.interrupted`), `GET/POST /api/session/{id}/permission` (`reject` and `once`, SSE `permission.asked` / `permission.replied`), and `GET /api/event` SSE.
  - Built-in `bash`/`shell` were denied and unavailable in the session.
  - **OpenCode `v2.6.6` Code Mode**: MCP tools are invoked via `tools.<server>.<tool>(...)` inside a confined JS runtime; host event normalizers must read `metadata.toolCalls` and suppress `session.reasoning.*` events from the Orb UI.
  - **Image handoff**: Both inline MCP `image` content blocks (converted to `data:image/png;base64,...` file parts) AND private mode-`0600` temp file paths work directly with `claude-agent/claude-haiku-4-5-20251001`.
- **Consequences**: Default to inline MCP PNG blocks for screenshot tools, retaining mode-`0600` temp-file mode (`HYPRUSE_SCREENSHOT_MODE=file`) as an explicit config fallback for models/providers that mishandle inline images.

## ADR-004: Wrap Hypruse `v0.17.0` Under Orb's Host Lease & Approval Gate (Visible Mode Only)
- **Decision**: Adopt Hypruse `v0.17.0` (`42aef3cb17b412a160f12a76b28019688ab6ce13`, MIT) as the Hyprland automation backend with `HYPRUSE_BACKGROUND=0`, `HYPRUSE_CLIPBOARD=0`, and `HYPRUSE_AUTH_GUARD` enabled, wrapped behind Orb's host-side lease/generation gate (disabling raw `launch` shell commands and gating mutating actions).
- **Evidence**:
  - The Omarchy host runs **Hyprland `0.57.2` with Lua IPC** (`hl.dispatch(...)`). Hypruse `v0.17.0` already handles both legacy and Lua IPC transparently AND protects against the `0.57.2` `/--batch` command-smuggling issue.
  - Built in 40 ms with `uv` (`mcp>=1.21.1,<3`). `HYPRUSE_READONLY=1` exposed the exact 7 read-only tools (`desktop`, `screenshot`, `zoom`, `ui`, `marks`, `binds`, `wait_for`).
  - Visible pointer click via `hypruse.input.click` hit a real GTK3 button on workspace 9 (`visible_click_ok: true`).
- **Consequences**: Never reimplement `hyprctl` Lua IPC or `zwlr_virtual_pointer_v1` in Phase 1+. Wrap Hypruse behind Orb's mediated MCP adapter so every mutating call checks the active lease epoch and cancellation state.

## ADR-005: Best-Effort AT-SPI Focus Observer + Explicit XWayland Unicode Handling
- **Decision**: Keep auto-IME strictly best-effort (`editable | noneditable | unknown`), backed by AT-SPI focus events correlated with Hyprland window identity, and always offer a one-tap manual keyboard fallback. Track `activewindow.xwayland` in the host text injector.
- **Evidence**:
  - On this Omarchy host, `org.a11y.Status.IsEnabled` defaults to `<false>` (though the AT-SPI bus is running).
  - GTK3 with `GTK_A11Y=atspi` + `NO_AT_BRIDGE=0` exposed `role: "text", focused: true, editable: true` even with global `IsEnabled=false`.
  - Qt6 (`QT_ACCESSIBILITY=1`), Chromium (`--force-renderer-accessibility`), `foot`, and `foot + nvim` did **not** register on AT-SPI while global `IsEnabled=false` — confirming terminals naturally fall back to `unknown` (no false auto-IME).
  - **Critical XWayland bug**: `wtype -- "hola ñ á é í ó ú ü Ñ ¿¡"` succeeded **identically** on GTK3 Wayland and Qt6 Wayland, but **corrupted to `"1234546474849404-4="`** on GTK3 XWayland (`xwayland: true`).
- **Consequences**: Phase 2 MUST NOT blindly run `wtype` with non-ASCII Unicode when `activewindow.xwayland == true`. Add an XWayland-safe path (e.g., X11 `xdotool`/opt-in clipboard paste with explicit notice) and document optional per-app/session AT-SPI setup in `scripts/doctor`.

## ADR-006: App-Owned `RemoteImeProxyView` + `TextureView` Viewer Surface + JDK 21 Toolchain Pin
- **Decision**: Do not build an Android IME service. Host a focusable app-owned `View` (`RemoteImeProxyView`) returning a custom `BaseInputConnection` with a bounded local composing buffer, single-commit semantics, and password `EditorInfo` flags (`TYPE_TEXT_VARIATION_PASSWORD | IME_FLAG_NO_PERSONALIZED_LEARNING | IME_FLAG_NO_EXTRACT_UI`). Layer a Compose floating orb over `TextureView` in the main viewer obeying `WindowInsets.safeDrawing.union(WindowInsets.ime)`. Pin `java = "21.0.2"` in `.mise.toml` (system default is JDK 27, which is incompatible with AGP `8.8.2`).
- **Evidence**: Verified in `ImeVideoSurfaceAndroidTest` on Android 36 emulator (`SurfaceView` created, orb taps never leaked to `SurfaceView`, Spanish `n->ñ` and `a->á` emitted exactly once with zero intermediate composing commits, Backspace/Enter and password flags verified). In Phase 1 live viewer verification, `SurfaceView` punched behind Compose's opaque window layer during screenshot compositing even while `MediaCodec` actively decoded `1904x1072` frames; switching `DesktopViewerScreen` to `TextureView` keeps video composited inside the Compose hierarchy with clean `offset`, `size`, pinch/pan, and overlay layering.

## ADR-007: Pluggable `AgentBackend` Strategy with Omarchy Discovery & Unified MCP Gating
- **Decision**: Replace the OpenCode-only host assumption with a pluggable `AgentBackend` interface (`host/src/agents/types.ts`) and Omarchy-aware discovery (`host/src/agents/discovery.ts`) mapping all 23 `omarchy default agent` IDs to 5 adapter families: `claude`, `opencode`, `codex`, `pi` (universal Omarchy baseline, incl. `local`), and generic `acp`. Enforce lease checks, cancellation, and risky-action approvals inside Orb's mediated MCP server (`orb-desktop-mcp`) rather than relying on each agent's own approval API.
- **Evidence**:
  - `pi` (`1.10.0`) is the only agent guaranteed installed on every Omarchy system (base package).
  - `claude 2.1.353` passed 5/5 end-to-end checks (`--tools ""`, `--strict-mcp-config`, inline MCP PNG vision, `--resume`, `734 ms` SIGTERM abort).
  - `opencode v2.6.6` passed end-to-end (`OPENCODE_CONFIG_DIR`, Code Mode MCP, `3 ms` interrupt ack, permission API, inline & file PNG vision).
  - `opencode acp`, `copilot --acp`, `agy acp`, and `omp --mode=acp` all passed ACP `protocolVersion: 1` `initialize` advertising `loadSession: true`, `promptCapabilities.image: true`, and `mcpCapabilities.http: true`.
  - `omp --mode=rpc --no-tools` passed `get_state` with `dumpTools: []` pre-wired to local `ollama/qwen3-4b-64k:latest` (`tools: true`, `vision: false`). `dsh` was found to have `dsh --profile headless --json`.
  - `pi --mode rpc` passed `get_state` (auth-gated on this host: `pi auth check` returned `not_ready`), and `codex app-server` passed `initialize` (prefer `app-server` over `exec --json`, which rejects interactive approvals).
- **Consequences**: Host discovery checks **both** binary presence and auth/model readiness (respecting `omarchy-agent-account-home` for `claude`/`codex`/`grok`), and Android stays completely agnostic to which backend runs on Omarchy. See [agent-strategies.md](agent-strategies.md).

## ADR-008: Rust Host Server (`orb-host` + `orbctl`)
- **Decision**: Override the initial TypeScript host server choice in Spec Section 4 and implement the Orb host service (`orb-host`), CLI/RPC bridge/MCP server (`orbctl`), policy/lease engine (`orb-policy`), Hyprland/AT-SPI focus & input adapter (`orb-tools`), and multi-agent orchestrator (`orb-agents`) as a **pure Rust Cargo workspace** under `host/`.
- **Rationale**: User explicitly requested Rust for the server. A single compiled Rust binary pair (`orb-host`, `orbctl`) eliminates Node/Bun runtime dependencies on target Omarchy machines, provides strict memory-safe framing/validation over Unix sockets (`SO_PEERCRED`) and stdio JSONL, integrates cleanly with `rusqlite` (bundled SQLite `0600`) and `tokio` async subprocess management, and matches `gliff-server`'s native Rust footprint.
- **Consequences**: Phase 0 TypeScript spike scripts move to `tests/spikes/phase0-ts/` as historical validation references; `host/` contains only the Rust Cargo workspace (`orb-protocol`, `orb-policy`, `orb-tools`, `orb-agents`, `orb-host`).
