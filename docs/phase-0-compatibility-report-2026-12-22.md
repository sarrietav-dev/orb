# Phase 0 Compatibility & Technical Validation Report

**Date:** 2026-12-22  
**Scope:** Phase 0 technical spikes only (no Phase 1+ production UI or features built)  
**Host Environment:** Omarchy Linux x86_64, `Hyprland 0.57.2` (Lua IPC), `HDMI-A-1` `1920x1080@60` (`scale: 1`), `gliff-server 0.5.1`, `opencode v2.6.6`, OpenSSH `sshd`, OpenJDK `21.0.2` (Android builds)  
**Android Environment:** `medium_phone` AVD (Android 36 / API 36, `sdk_gphone64_x86_64`) — **no physical Samsung phone was attached during Phase 0**

---

## Validation Scorecard

| Spike Area | Result | Test Environment | Key Empirical Evidence |
|---|---|---|---|
| **Gliff `v0.5.1` wire framing & CBOR** | PASS | Rust (`cargo test`) + Android JVM (`GliffWireFixturesTest`) | Byte-for-byte parity across 25 Rust-generated fixtures (`client_*`, `server_*`, unknown future message skip, 4 negative fixtures rejected before allocation). |
| **Gliff `v0.5.1` live `Single420` capture (GPU & CPU)** | PASS | Live Omarchy host (`/usr/bin/gliff-server 0.5.1` on `HDMI-A-1`) | Both modes negotiated `1904x1072` (`scale_milli=992`, **`extradata_len=0`**). GPU: High L5.1, single slice, 15 frames, 2 IDRs, `kf_req=4 -> kf_rsp=5`. CPU (OpenH264): Constrained Baseline L4.0, 4 slices, 15 frames, 3 IDRs, `kf_req=4 -> kf_rsp=5`. |
| **Android `MediaCodec` H.264 `Single420` decode** | PASS | Android 36 `medium_phone` emulator (`GliffAvcDecoderAndroidTest`) | Both real captured streams (GPU High L5.1 & CPU Baseline L4.0 4-slice) decoded `>=10` frames to `ImageReader` at `1904x1072` with `FrameAck` callbacks. Gap detection triggered `RequestKeyframe`. |
| **SSHJ `0.39.0` dual concurrent `exec` & host-key pinning** | PASS | Android 36 ART (`SshDualChannelAndroidTest`) vs ephemeral OpenSSH `sshd` over `adb reverse` | `OK (1 test)` in `0.949s`. Mismatched SHA-256 host key rejected at `[preauth]`. Valid pinned Ed25519 key sustained throttled 500-chunk stream + low-latency 5-exchange control channel simultaneously. |
| **OpenCode `v2.6.6` HTTP/SSE API & scoped isolation** | PASS | Live Omarchy host (`opencode serve` in temp dir) | 175-path OpenAPI 3.1.0 contract captured (`protocol/opencode-v2.6.6-contract.md`). HTTP Basic Auth required. `~/.config/opencode/opencode.json` untouched. Built-in `bash`/`shell` denied and unavailable. |
| **OpenCode `v2.6.6` MCP, resume, permissions & abort** | PASS | Live Omarchy host (`opencode/nemotron-3.5-super-vl-free`) | MCP `orb_spike` connected; `orb_ping_tool` -> `ORB_SPIKE_OK:alpha42`; turn 2 resume remembered `alpha42`; permission API `reject`/`once` emitted `permission.asked`/`permission.replied`; interrupt ack in **3 ms** (`session.execution.interrupted`). |
| **OpenCode `v2.6.6` VL image handoff** | PASS | Live Omarchy host (`claude-agent/claude-haiku-4-5-20251001`) | Inline MCP `image` content block (`orb_image_tool`, converted by OpenCode to `data:image/png;base64,...`) and mode-`0600` temp file fallback (`orb_image_file_tool`) both identified bright blue background + red center square in ~5.1–5.4 s. |
| **Hypruse `v0.17.0` on Hyprland `0.57.2`** | PASS | Live Omarchy host (`uv` venv, workspace 9) | Built in 40 ms. Handles Hyprland `0.57.2` Lua IPC natively. `HYPRUSE_READONLY=1` exposed 7 read-only tools; `desktop` & `screenshot` file mode passed; `hypruse.input.click` hit a live GTK3 button (`visible_click_ok: true`). |
| **Omarchy AT-SPI focus observer** | PARTIAL | Live Omarchy host (workspace 9, `org.a11y.Status.IsEnabled=<false>`) | GTK3 (`GTK_A11Y=atspi`, `NO_AT_BRIDGE=0`) exposed `role: "text", focused: true, editable: true` even with `IsEnabled=false`. Qt6 (`QT_ACCESSIBILITY=1`), Chromium (`--force-renderer-accessibility`), `foot`, and `foot + nvim` did **not** register on AT-SPI while global `IsEnabled=false` (confirming safe `unknown` fallback for terminals). |
| **Omarchy `wtype` Unicode injection** | PARTIAL | Live Omarchy host (workspace 9) | GTK3 Wayland & Qt6 Wayland: **EXACT MATCH** for `hola ñ á é í ó ú ü Ñ ¿¡`. **GTK3 XWayland (`xwayland: true`): BROKEN** — corrupted to `1234546474849404-4=`. |
| **Android `RemoteImeProxyView` + `SurfaceView` + orb overlay** | PASS | Android 36 `medium_phone` emulator (`ImeVideoSurfaceAndroidTest`) | `SurfaceView` created, floating orb tap did not leak through (`surfaceTaps == 0`), Spanish `n->ñ` & `a->á` emitted exactly once with zero intermediate composing commits, Backspace/Enter and password `EditorInfo` flags passed. |
| **Multi-agent strategies (`claude`, `pi`, `codex`, `ACP`)** | PASS / PARTIAL | Live Omarchy host (`host/src/spikes/multi-agent-spike.ts`) | **Claude `2.1.353`**: 5/5 PASS (`--tools ""`, MCP PNG vision, `--resume`, `734 ms` abort). **ACP `v1`**: 3/3 `initialize` PASS (`opencode`, `copilot`, `agy`). **Pi `1.10.0`**: RPC `get_state` PASS (`pi auth check` returned `not_ready` here). **Codex `0.179.0`**: `app-server` init PASS (`exec` failed due to `opencode-go/gpt-6-luna` on ChatGPT auth). Full matrix: [agent-strategies.md](agent-strategies.md). |
| **Physical Samsung hardware / Samsung Keyboard / Tailscale / HW AVC** | PENDING | Not attached during Phase 0 | Must be validated on physical Samsung Android device over real Wi-Fi LAN and Tailscale before declaring Phase 1/2 production sign-off. |

---

## Critical Compatibility Issues & Mitigations

1. **Gliff `0.5.1` delivers SPS/PPS in-band (`extradata_len == 0`) and aligns `1920x1080` -> `1904x1072`** (`scale_milli = 992`).
   - *Mitigation*: `GliffAvcDecoder` extracts Annex-B SPS/PPS from the first IDR access unit and maps pointer coordinates using `scale_milli`.
2. **Android software `MediaCodec` input buffer starvation during multi-slice IDR bursts.**
   - *Found during Phase 0*: OpenH264 4-slice `live-single420-cpu.bin` initially failed frame 2 with a 10 ms `dequeueInputBuffer` timeout.
   - *Mitigation*: Drain output buffers inside the bounded input-buffer retry loop (`GliffAvcDecoder.kt`). Fixed and passing.
3. **OpenCode `v2.6.6` API breaking changes & Code Mode.**
   - Older `@opencode-ai/sdk` (`1.19.6`) does not match `v2.6.6`'s `/api/*` OpenAPI 3.1.0 contract. `opencode serve` enforces HTTP Basic Auth (`opencode:<server password>`). MCP tools run inside a confined Code Mode JS runtime (`tools.<server>.<tool>(...)`). `session.reasoning.*` streams must be filtered out of Orb's UI.
   - Free model `opencode/nemotron-3.5-super-vl-free` experienced intermittent HTTP `503` upstream outages (`session.retry.scheduled`) during image turns; `claude-agent/claude-haiku-4-5-20251001` passed both inline and file-path image tests cleanly.
4. **Hyprland `0.57.2` Lua IPC.**
   - Legacy `hyprctl dispatch workspace 9` fails with exit code `7` (`hl.dispatch(...)` required).
   - *Mitigation*: Adopt Hypruse `v0.17.0`, which already translates dispatchers to Lua IPC and blocks the `0.57.2` `/--batch` token smuggling issue.
5. **XWayland Unicode corruption with `wtype`.**
   - Sending `hola ñ á é í ó ú ü Ñ ¿¡` via `wtype` to an XWayland window outputs `1234546474849404-4=`.
   - *Mitigation*: In Phase 2, host text injection must check `activewindow.xwayland` and route XWayland non-ASCII input through an X11-safe injector or explicit opt-in clipboard fallback.
6. **AT-SPI disabled globally by default on Omarchy (`org.a11y.Status.IsEnabled=<false>`).**
   - Qt6 and Chromium did not publish accessibility trees with `IsEnabled=false`.
   - *Mitigation*: Keep auto-IME best-effort (`editable | noneditable | unknown`) with one-tap manual keyboard fallback, and explain optional accessibility opt-in inside `scripts/doctor`.
7. **System default JDK 27 breaks AGP `8.8.2`.**
   - *Mitigation*: Pin `java = "21.0.2"` in `.mise.toml` and pass `JAVA_HOME` explicitly in Gradle commands.

---

## Verification Artifacts

- Gliff fixtures & live capture summary: [manifest.json](file:///home/sebas/Projects/tries/2026-12-22-orb/protocol/fixtures/gliff/manifest.json), [live-capture-summary.json](file:///home/sebas/Projects/tries/2026-12-22-orb/protocol/fixtures/gliff/live-capture-summary.json)
- OpenCode v2.6.6 contract & results: [opencode-v2.6.6-contract.md](file:///home/sebas/Projects/tries/2026-12-22-orb/protocol/opencode-v2.6.6-contract.md), [opencode-spike-results.json](file:///home/sebas/Projects/tries/2026-12-22-orb/docs/artifacts/opencode-spike-results.json), [opencode-image-handoff-results.json](file:///home/sebas/Projects/tries/2026-12-22-orb/docs/artifacts/opencode-image-handoff-results.json)
- Omarchy focus/input/click results: [omarchy-focus-input-results.json](file:///home/sebas/Projects/tries/2026-12-22-orb/docs/artifacts/omarchy-focus-input-results.json)
- Architectural decisions & pins: [architectural-decisions.md](file:///home/sebas/Projects/tries/2026-12-22-orb/docs/architectural-decisions.md), [dependency-pins.md](file:///home/sebas/Projects/tries/2026-12-22-orb/docs/dependency-pins.md)

## Exact Reproduction Commands

```bash
# 1. Gliff Rust fixtures & live Single420 captures (requires active Hyprland)
cd tests/gliff-fixtures && cargo test
cargo run -- capture-live ../../protocol/fixtures/gliff HDMI-A-1 15

# 2. OpenCode v2.6.6 & multi-agent strategy spikes (isolated configs)
cd host && bun run src/agents/discovery.ts
cd host && bun run src/spikes/opencode-spike.ts
cd host && bun run src/spikes/opencode-image-spike.ts
cd host && bun run src/spikes/multi-agent-spike.ts

# 3. Hypruse & Omarchy focus/input/visible-click matrix (workspace 9, restores original)
/usr/bin/python3 tests/spikes/omarchy-focus-input-spike.py

# 4. Android JVM unit tests (JDK 21)
cd android && JAVA_HOME=/home/sebas/.local/share/mise/installs/java/21.0.2 \
  ANDROID_HOME=/home/sebas/Android/Sdk \
  /home/sebas/.gradle/wrapper/dists/gradle-8.13-bin/5xuhj0ry160q40clulazy9h7d/gradle-8.13/bin/gradle \
  :gliff-client:testDebugUnitTest --no-daemon

# 5. Android emulator instrumented tests (with medium_phone booted)
#    Runs GliffAvcDecoderAndroidTest + ImeVideoSurfaceAndroidTest
cd android && JAVA_HOME=/home/sebas/.local/share/mise/installs/java/21.0.2 \
  ANDROID_HOME=/home/sebas/Android/Sdk \
  /home/sebas/.gradle/wrapper/dists/gradle-8.13-bin/5xuhj0ry160q40clulazy9h7d/gradle-8.13/bin/gradle \
  :gliff-client:connectedDebugAndroidTest :app:connectedDebugAndroidTest --no-daemon

# 6. Android SSHJ dual-channel & strict host-key pinning test
cd android && JAVA_HOME=/home/sebas/.local/share/mise/installs/java/21.0.2 \
  ANDROID_HOME=/home/sebas/Android/Sdk \
  /home/sebas/.gradle/wrapper/dists/gradle-8.13-bin/5xuhj0ry160q40clulazy9h7d/gradle-8.13/bin/gradle \
  :gliff-client:installDebugAndroidTest --no-daemon
bash tests/spikes/run-android-ssh-test.sh
```

## Readiness Recommendation for Phase 1

**Ready to proceed to Phase 1 (real read-only stream viewer)** once you review these Phase 0 findings. All core technical foundations are validated end-to-end across Gliff `v0.5.1`, Android `MediaCodec`, SSHJ concurrent `exec` channels, OpenCode `v2.6.6`, and Hypruse `v0.17.0` on Hyprland `0.57.2`.

**Open decisions / pending hardware checks before or during Phase 1–2:**
1. Attach a **physical Samsung Android phone** over LAN & Tailscale to verify hardware `MediaCodec` High L5.1 decode latency, Samsung Keyboard composing behavior, and real wireless throughput.
2. Choose the **XWayland non-ASCII text injection strategy** for Phase 2 (`xdotool` vs explicit opt-in clipboard paste).
3. Confirm whether you want `org.a11y.Status.IsEnabled` left off (with manual keyboard fallback default) or documented as an optional per-user toggle for Qt6/Chromium auto-IME.
