# Multi-Agent Discovery & Backend Strategies (Omarchy)

**Date:** 2026-12-22  
**Context:** Not every Omarchy machine has OpenCode installed. Rather than writing 20 bespoke adapters, Orb maps the entire Omarchy AI catalog (**20 user-specified items + Omarchy base `pi`**) onto **5 protocol strategy families** plus **Ollama** as a local model runtime.

Artifacts: [opencode-spike-results.json](artifacts/opencode-spike-results.json), [opencode-image-handoff-results.json](artifacts/opencode-image-handoff-results.json), [multi-agent-spike-results.json](artifacts/multi-agent-spike-results.json), [extra-agents-probe.json](artifacts/extra-agents-probe.json).

---

## 1. The 5 Protocol Strategy Families (+ Ollama)

1. **`claude` (`stream-json`)** — `Claude Code` (`-p --output-format stream-json --verbose --mcp-config --strict-mcp-config --tools ""`). **Tier 1, 5/5 verified.**
2. **`opencode` (v2 HTTP/SSE)** — `OpenCode` (loopback `opencode serve` + Basic Auth + Code Mode MCP). **Tier 1, verified.** Also covers `Kilo` (OpenCode fork, untested).
3. **`acp` (Agent Client Protocol `v1` stdio JSON-RPC)** — **Single generic adapter** covering `Antigravity` (`agy acp`), `GitHub Copilot` (`copilot --acp`), `Oh My Pi` (`omp --mode=acp`), and `OpenCode` (`opencode acp`). **4/4 `initialize` verified!** Also the target standard for future Omarchy harnesses.
4. **`pi` (`--mode rpc` strict LF JSONL stdio)** — `Pi` (**guaranteed base Omarchy package**), `Local model` (`omarchy-models overlay pi`), and `Oh My Pi` (`omp --mode=rpc --no-tools` verified `dumpTools: []`!).
5. **`codex` (`app-server` JSON-RPC stdio)** — `Codex` (prefer `app-server` over `exec --json`, which rejects interactive approvals; also supports `--oss --local-provider ollama`).
6. **`Ollama` (Local Model Runtime — NOT an agent harness)** — Discovered separately via `ollama list` + `ollama show`. Routed through `omp` (already pre-wired to `ollama/qwen3-4b-64k:latest`), `pi`, `opencode`, or `codex --oss --local-provider ollama`. Note: local `qwen3:4b` supports `completion`, `tools`, and `thinking`, **not `vision`** — GUI screenshot fallback requires a vision-capable Ollama model.

---

## 2. Complete Strategy Table (All 20 Named Items + Omarchy Base `Pi`)

| # | Name | Omarchy ID | Arch Package | Installed on Host | Strategy Family | Isolation / Tool-Disable | Phase 0 Evidence | Phase 3 Recommendation |
|---|---|---|---|---|---|---|---|---|
| 1 | **Claude Code** | `claude` | `claude-code` | Yes (`2.1.353`) | `claude` (`stream-json`) | `--tools ""` + `--strict-mcp-config` | **Live E2E 5/5 PASS** (MCP, PNG vision, `--resume`, `734 ms` abort) | **Implement Tier 1** |
| 2 | **Codex** | `codex` | `openai-codex` | Yes (`0.179.0`) | `codex` (`app-server`) | `--sandbox read-only` + `-c mcp_servers` | `app-server` init PASS; `exec` failed (model mismatch on ChatGPT auth) | **Implement Tier 1** (via `app-server`) |
| 3 | **OpenCode** | `opencode` | `opencode` | Yes (`v2.6.6`) | `opencode` (HTTP/SSE) + `acp` | `OPENCODE_CONFIG_DIR` + `permission: deny` | **Live E2E PASS** (Code Mode MCP, PNG vision, permissions, `3 ms` abort) + ACP init PASS | **Implement Tier 1** |
| 4 | **Oh My Pi** | `omp` | `oh-my-pi` | Yes (`19.8.6`) | `acp` (primary) / `pi` RPC | `--no-tools` (`dumpTools: []` verified) | **ACP v1 init PASS** (`image`, `http+sse`, `resume`) + **RPC `get_state` PASS** (pre-wired to Ollama!) | **Implement via `acp` / `pi`** |
| 5 | **Pi** *(Omarchy base)* | `pi` | *(base pkg)* | Yes (`1.10.0`) | `pi` (`--mode rpc`) | `--no-builtin-tools --no-extensions` + `.pi/mcp.json` (`--approve`) | RPC `get_state` PASS; auth-gated (`not_ready` on 5 providers here) | **Implement as baseline fallback** |
| 6 | **Antigravity** | `agy` | `antigravity-cli` | Yes (`1.6.1`) | `acp` (`agy acp`) | `--sandbox` / ACP MCP mediation | **ACP v1 init PASS** (`image`, `audio`, `resume`, `http` MCP) | **Covered by generic `acp`** |
| 7 | **GitHub Copilot** | `copilot` | `github-copilot-cli` | Yes (`1.0.129`) | `acp` (`copilot --acp`) | ACP MCP mediation | **ACP v1 init PASS** (`image`, `http+sse` MCP) | **Covered by generic `acp`** |
| 8 | **Kilo** | `kilo` | `kilocode-cli` | No | `opencode` (fork) | Same as OpenCode (verify on install) | Not installed (Omarchy script notes OpenCode flags) | Reuse `opencode` adapter when installed |
| 9 | **Cursor CLI** | `cursor-agent` | `cursor-cli` | Yes (`2026.12.15`) | `headless-jsonl-candidate` | `.cursor/mcp.json`; no verified `--tools ""` / `--strict-mcp-config` | CLI inspected (`Not logged in`) | Defer until tool-disable & auth validated |
| 10 | **DeepSeek Harness** | `dsh` | `deepseek-dsh` | Yes (`0.3.0-rc.4`) | `headless-jsonl-candidate` | `dsh --profile headless --json --session-id --permission-mode` | CLI inspected (corrects earlier web-only assumption!) | Evaluate in Phase 3+ if user wants `dsh` |
| 11 | **Crush** | `crush` | `crush-bin` | Yes (`v1.1.0`) | `unsupported-tui-only` | `crush run` (no JSON event stream / strict MCP flag verified) | CLI inspected | Defer until ACP or JSON stream exists |
| 12 | **Amp** | `amp` | `amp-cli` | No | `unsupported-tui-only` | Piped stdin / `--execute` | Not installed — Omarchy script only | Defer |
| 13 | **Devin** | `devin` | `devin-cli` | No | `unsupported-tui-only` | Unverified | Not installed — Omarchy script only | Defer |
| 14 | **Freebuff** | `freebuff` | `freebuff` | No | `unsupported-tui-only` | No prompt/permission flags | Not installed — Omarchy script only | Unsupported (no prompt API) |
| 15 | **Grok Build** | `grok` | `grok-cli` | No | `unsupported-tui-only` | Multi-account via `GROK_HOME` | Not installed — Omarchy script only | Defer (probe ACP when installed) |
| 16 | **Kimi Code** | `kimi` | `kimi-code` | No | `unsupported-tui-only` | `--prompt` print-only | Not installed — Omarchy script only | Defer |
| 17 | **MiniMax Code** | `mcode` | `minimax-code` | No | `unsupported-tui-only` | Exec-mode permissions only | Not installed — Omarchy script only | Defer |
| 18 | **Muse Code** | `muse` | `muse-code` | No | `unsupported-tui-only` | `--approval-mode never` | Not installed — Omarchy script only | Defer |
| 19 | **Ori** | `ori` | `openrouter-ori` | No | `unsupported-tui-only` | Harness launcher (`ori code`) | Not installed — Omarchy script only | Defer |
| 20 | **Qwen Code** | `qwen` | `qwen-code` | No | `unsupported-tui-only` | `--prompt-interactive` | Not installed — Omarchy script only | Defer |
| 21 | **Ollama** *(runtime)* | *(provider)* | `ollama` | Yes (`0.40.19`) | Routed via `omp` / `pi` / `opencode` / `codex --oss` | Depends on host harness | **Probed**: `qwen3:4b` & `qwen3-4b-64k:latest` (`tools: true`, `vision: false`) | Enable local semantic-only; prompt for VL model for GUI screenshots |

---

## 3. Selection Policy (`host/src/agents/discovery.ts`)

1. Explicit Orb override (`ORB_AGENT=<id>`) if installed and tier-ready (`claude`, `opencode`, `codex`, `omp`, `pi`, `acp`).
2. User's `omarchy default agent` (`~/.config/omarchy/defaults/agent`) if tier-ready and **authenticated**.
3. Ranked fallback across installed, authenticated harnesses (`opencode` → `claude` → `codex` → `omp` → `pi` → `agy` → `copilot`).
4. Local/offline fallback via **Ollama** routed through `omp` / `pi` (when a tool-capable local model is installed; warn if no vision model is available for GUI screenshots).

## 4. Unified Safety & Approval Architecture

Security does **not** depend on each agent's native permission UI:
1. Disable built-in shell/file tools wherever supported (`claude --tools ""`, `opencode` `permission: deny`, `pi --no-builtin-tools`, `omp --no-tools`).
2. Route all desktop mutations through Orb's single mediated MCP server (`orb-desktop-mcp`) wrapping Hypruse `v0.17.0` (`HYPRUSE_BACKGROUND=0`, `HYPRUSE_CLIPBOARD=0`, `HYPRUSE_AUTH_GUARD`).
3. Enforce lease generation checks, cancellation, and risky-action approvals inside `orb-desktop-mcp` / `orb-host`, emitting one normalized `approval.required` event to Android regardless of backend.
