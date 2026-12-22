# Multi-Agent Discovery & Backend Strategies (Omarchy)

**Date:** 2026-12-22  
**Context:** Not every Omarchy machine has OpenCode installed. Reading `/usr/share/omarchy/bin/omarchy-default-agent` and `/usr/share/omarchy/bin/omarchy-agent` shows **23 curated Omarchy agent IDs**, with **`pi`** as the only base-package agent guaranteed on every install (and `local` models run through `pi` via `omarchy-models overlay pi`).

---

## 1. Empirical Validation Matrix (Phase 0)

All tests ran on this host without mutating user configs (`~/.config/opencode`, `~/.claude`, `~/.codex`, `~/.pi`, `~/.config/omarchy`). Artifacts: [opencode-spike-results.json](artifacts/opencode-spike-results.json), [opencode-image-handoff-results.json](artifacts/opencode-image-handoff-results.json), [multi-agent-spike-results.json](artifacts/multi-agent-spike-results.json).

| Strategy Family | Tested Binary | Wire Protocol | Scoped MCP Stdio | Disable Built-in Shell/Files | Inline MCP Images | Native Approval API | Native Abort | Session Resume | Phase 0 Status |
|---|---|---|---|---|---|---|---|---|---|
| **`claude`** | `claude 2.1.353` | `-p --output-format stream-json --verbose` | **PASS** (`--mcp-config --strict-mcp-config`) | **PASS** (`--tools ""` -> `NO_BUILTIN_TOOLS`) | **PASS** (identified blue bg + red square) | Via MCP gate (`--permission-prompt-tool` optional) | **PASS** (`SIGTERM`, exit `143` in `734 ms`) | **PASS** (`--resume <id>`) | **Tier 1 — Fully Verified** |
| **`opencode`** | `opencode v2.6.6` | Loopback HTTP/SSE + Basic Auth (`opencode serve`) | **PASS** (`OPENCODE_CONFIG_DIR`) | **PASS** (`permission: deny`, Code Mode confined) | **PASS** (`claude-haiku-4-5-20251001`, converted to `data:image/png`) | **PASS** (`/api/session/{id}/permission`, `permission.asked`/`replied`) | **PASS** (`POST .../interrupt`, **`3 ms`** ack) | **PASS** (turn 2 remembered `alpha42`) | **Tier 1 — Fully Verified** |
| **`acp`** (generic) | `opencode acp 2.6.6`, `copilot --acp 1.0.129`, `agy acp 1.6.1` | JSON-RPC stdio (`protocolVersion: 1`) | Advertised (`mcpCapabilities.http: true`; stdio baseline) | Needs per-agent flag/test | Advertised (`promptCapabilities.image: true` on all 3) | Needs per-turn test | Needs per-turn test | Advertised (`loadSession: true` on all 3; `resume` on OpenCode & Agy) | **Tier 2 — Handshake Verified (3/3)** |
| **`pi`** | `pi 1.10.0` (Omarchy base pkg) | `--mode rpc` strict LF JSONL stdio | `.pi/mcp.json` (`--approve` required for untrusted cwd) | `--no-builtin-tools --no-extensions` (flag verified in CLI help) | `images` supported in RPC `prompt` docs | `extension_ui_request` / MCP gate | `{"type":"abort"}` documented | `--session` / `--session-dir` | **Tier 2 — RPC `get_state` Verified; Auth-Gated** (`pi auth check` -> `not_ready` on all 5 checked providers here) |
| **`codex`** | `codex-cli 0.179.0` | `app-server` JSON-RPC stdio (`exec --json` lacks interactive approvals) | Inline `-c mcp_servers.<name>=...` | `--sandbox read-only` (needs full tool-disable test) | Untested (model error) | `app-server` required (`exec` rejects approvals) | Untested | `resume` supported | **Tier 2 — `app-server` Init Verified; Config Model Mismatch** (`opencode-go/gpt-6-luna` rejected by ChatGPT auth) |

---

## 2. Complete Omarchy Agent Catalog Mapping (All 23 IDs)

Source: `/usr/share/omarchy/bin/omarchy-default-agent`.

| Omarchy ID | Strategy | Default Rank | Account Home Env | Present on Host? | Notes |
|---|---|---|---|---|---|
| `opencode` | `opencode` | 10 | — | Yes (`v2.6.6`) | Current `omarchy default agent`; also supports `opencode acp` |
| `claude` | `claude` | 20 | `CLAUDE_CONFIG_DIR` | Yes (`2.1.353`) | Verified 5/5 end-to-end with `--tools ""` |
| `codex` | `codex` | 30 | `CODEX_HOME` | Yes (`0.179.0`) | Prefer `app-server` over `exec --json` for approvals |
| `pi` | `pi` | 40 | — | Yes (`1.10.0`) | **Guaranteed on every Omarchy install** |
| `local` | `pi` | 45 | — | Yes (via `pi`) | Uses `omarchy-models overlay pi` + `~/.config/omarchy/defaults/local-model` |
| `agy` | `acp` | 50 | — | Yes (`1.6.1`) | ACP `initialize` verified (`image` + `audio` + `resume`) |
| `copilot` | `acp` | 55 | — | Yes (`1.0.129`) | ACP `initialize` verified (`image` + `sse`) |
| `kilo` | `opencode` | 60 | — | No | Built on OpenCode; shares flags (untested) |
| `cursor-agent` | `unsupported-tui-only` | 70 | — | Yes (`2026.12.15`) | Has `--output-format stream-json`; validate MCP/tool-disable before promoting |
| `omp` | `pi` | 75 | — | Yes (`19.8.6`) | Oh My Pi; evaluate Pi RPC compatibility |
| `grok` | `unsupported-tui-only` | 90 | `GROK_HOME` | No | Unverified headless MCP contract |
| `openclaw` | `unsupported-tui-only` | 91 | — | No | Gateway-managed runtime |
| `hermes` | `unsupported-tui-only` | 92 | — | Yes | Unverified headless MCP contract |
| `crush` | `unsupported-tui-only` | 93 | — | Yes (`v1.1.0`) | Unverified headless MCP contract |
| `ori` | `unsupported-tui-only` | 94 | — | No | Harness launcher |
| `muse` | `unsupported-tui-only` | 95 | — | No | Unverified headless MCP contract |
| `kimi` | `unsupported-tui-only` | 96 | — | No | `--prompt` print mode only |
| `qwen` | `unsupported-tui-only` | 97 | — | No | Unverified headless MCP contract |
| `dsh` | `unsupported-tui-only` | 98 | — | Yes (`0.3.0-rc.4`) | Web UI only; no starting prompt flag |
| `mcode` | `unsupported-tui-only` | 99 | — | No | Unverified |
| `freebuff` | `unsupported-tui-only` | 100 | — | No | No prompt or permission flags |
| `devin` | `unsupported-tui-only` | 101 | — | No | Unverified |
| `amp` | `unsupported-tui-only` | 102 | — | No | Piped stdin prompt |

---

## 3. Selection Policy (`host/src/agents/discovery.ts`)

1. Explicit Orb override (`ORB_AGENT=<id>`) if installed and supported.
2. User's `omarchy default agent` (`~/.config/omarchy/defaults/agent`) if mapped to a supported strategy and **installed + authenticated**.
3. Ranked fallback across installed, authenticated Tier-1 strategies (`opencode` → `claude` → `codex` → `pi` → `acp`).
4. Universal Omarchy baseline: `pi` (including `local` models via `omarchy-models overlay pi`).

**Key lesson from Phase 0:** Presence on `PATH` is **not** enough!
- `pi` is installed on every Omarchy machine, yet `pi auth check` returned `not_ready` on all 5 checked providers here.
- `codex` is installed and signed in, yet its user config pinned an incompatible model (`opencode-go/gpt-6-luna` on ChatGPT auth).
- Therefore Phase 3 discovery MUST run a lightweight readiness/auth check (e.g. `pi auth check`, `claude` probe, OpenCode `/api/provider`) and resolve Omarchy's active multi-account home via `omarchy-agent-account-home <claude|codex|grok>`.

---

## 4. Unified Safety & Approval Architecture Across All Agents

Different agents have very different native permission APIs (`opencode` has HTTP permissions, `codex exec` auto-rejects prompts, `pi` has none by default). Orb should **not** depend on each agent's own approval UI for security:

1. **Strip built-in shell/file tools** whenever the backend allows (`claude --tools ""`, `opencode` `permission: deny`, `pi --no-builtin-tools --no-extensions`).
2. **Route every desktop action through Orb's single mediated MCP server (`orb-desktop-mcp`)** wrapping Hypruse `v0.17.0` (`HYPRUSE_BACKGROUND=0`, `HYPRUSE_CLIPBOARD=0`, `HYPRUSE_AUTH_GUARD`).
3. **Enforce lease epoch, cancellation, and risky-action approvals inside `orb-desktop-mcp` / `orb-host`**, surfacing a single unified `approval.required` event over Orb's control protocol regardless of which agent backend is active.
4. **Normalize event streams** (`host/src/agents/types.ts`) so Android only ever sees `status`, `tool_started`, `tool_completed`, `approval_required`, `clarification_required`, `completed`, `failed`, and `cancelled` — never raw hidden reasoning or backend-specific schemas.
