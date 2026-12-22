/**
 * Pluggable AgentBackend contract for Orb's host runtime.
 *
 * OpenCode is NOT assumed to be installed on every Omarchy machine.
 * On Omarchy, `pi` is the only base-package agent guaranteed present (and runs
 * `local` models via `omarchy-models overlay pi`), while the 20 curated AI items
 * map cleanly onto 5 protocol adapter families plus Ollama as a local model runtime.
 */

export type AgentBackendId = "pi" | "opencode" | "claude" | "codex" | "acp";

export type AgentStrategyFamily = AgentBackendId | "headless-jsonl-candidate" | "unsupported-tui-only";

export type OmarchyAgentId =
  | "local"
  | "pi"
  | "omp"
  | "opencode"
  | "ori"
  | "claude"
  | "codex"
  | "grok"
  | "openclaw"
  | "agy"
  | "hermes"
  | "copilot"
  | "crush"
  | "cursor-agent"
  | "muse"
  | "kimi"
  | "qwen"
  | "dsh"
  | "mcode"
  | "freebuff"
  | "kilo"
  | "devin"
  | "amp";

export interface AgentCapabilities {
  mcpStdio: boolean;
  mcpInlineImages: boolean;
  builtInToolDisable: boolean;
  nativeApprovalApi: boolean;
  nativeAbort: boolean;
  sessionResume: boolean;
  localModelOverlay: boolean;
}

export interface DiscoveredAgent {
  omarchyId: OmarchyAgentId;
  displayName: string;
  archPackage: string | null;
  strategy: AgentStrategyFamily;
  binary: string;
  installed: boolean;
  version: string | null;
  binaryPath: string | null;
  isOmarchyDefault: boolean;
  accountHomeEnv: string | null;
  accountHome: string | null;
  localModelOverlay: string | null;
  rank: number;
  notes: string;
}

export interface OllamaModelInfo {
  name: string;
  size: string;
  capabilities: string[];
  visionCapable: boolean;
  toolsCapable: boolean;
}

export interface OllamaStatus {
  installed: boolean;
  version: string | null;
  models: OllamaModelInfo[];
}

export type NormalizedAgentEvent =
  | { type: "status"; status: string; source: string }
  | { type: "tool_started"; tool: string; label: string }
  | { type: "tool_completed"; tool: string; ok: boolean }
  | { type: "text_delta"; text: string }
  | { type: "approval_required"; requestId: string; action: string; target: string; effect: string }
  | { type: "clarification_required"; questionId: string; question: string }
  | { type: "completed"; summary: string }
  | { type: "failed"; error: string }
  | { type: "cancelled"; reason: string };

export interface AgentSessionOptions {
  cwd: string;
  mcpServerCommand: string[];
  model?: string;
  env?: Record<string, string>;
  systemPromptAppend?: string;
}

export interface AgentSessionHandle {
  sessionId: string;
  backend: AgentBackendId;
}

export interface AgentBackend {
  readonly id: AgentBackendId;
  readonly capabilities: AgentCapabilities;
  probe(): Promise<{ available: boolean; version: string | null; reason?: string }>;
  createSession(opts: AgentSessionOptions): Promise<AgentSessionHandle>;
  resumeSession(sessionId: string, opts: AgentSessionOptions): Promise<AgentSessionHandle>;
  submitInstruction(handle: AgentSessionHandle, instruction: string): Promise<void>;
  subscribeEvents(
    handle: AgentSessionHandle,
    onEvent: (event: NormalizedAgentEvent) => void,
  ): () => void;
  respondApproval(
    handle: AgentSessionHandle,
    requestId: string,
    decision: "once" | "reject",
  ): Promise<void>;
  abort(handle: AgentSessionHandle): Promise<{ ackMs: number }>;
  dispose(): Promise<void>;
}

/**
 * Maps every curated Omarchy agent ID (from `/usr/share/omarchy/bin/omarchy-default-agent`
 * and `omarchy-install-ai-cli`) to an Orb protocol strategy family.
 * Note: Ollama is NOT an agent harness; it is discovered separately as a local model provider
 * routed through `omp`, `pi`, `opencode`, or `codex --oss --local-provider ollama`.
 */
export const OMARCHY_AGENT_STRATEGIES: Record<
  OmarchyAgentId,
  {
    displayName: string;
    archPackage: string | null;
    strategy: AgentStrategyFamily;
    binary: string;
    accountHomeEnv: string | null;
    rank: number;
    notes: string;
  }
> = {
  opencode: { displayName: "OpenCode", archPackage: "opencode", strategy: "opencode", binary: "opencode", accountHomeEnv: null, rank: 10, notes: "Tier 1: verified v2.6.6 HTTP/SSE + Basic Auth + Code Mode MCP + acp" },
  claude: { displayName: "Claude Code", archPackage: "claude-code", strategy: "claude", binary: "claude", accountHomeEnv: "CLAUDE_CONFIG_DIR", rank: 20, notes: "Tier 1: verified 5/5 stream-json + --tools \"\" + --strict-mcp-config" },
  codex: { displayName: "Codex", archPackage: "openai-codex", strategy: "codex", binary: "codex", accountHomeEnv: "CODEX_HOME", rank: 30, notes: "Tier 1: app-server JSON-RPC init verified; supports --oss --local-provider ollama" },
  omp: { displayName: "Oh My Pi", archPackage: "oh-my-pi", strategy: "acp", binary: "omp", accountHomeEnv: null, rank: 35, notes: "Verified ACP v1 init + Pi RPC get_state (--no-tools -> dumpTools: []); pre-wired to Ollama" },
  pi: { displayName: "Pi", archPackage: null, strategy: "pi", binary: "pi", accountHomeEnv: null, rank: 40, notes: "Base Omarchy package: --mode rpc + --no-builtin-tools + .pi/mcp.json (--approve)" },
  local: { displayName: "Local model (Pi)", archPackage: null, strategy: "pi", binary: "pi", accountHomeEnv: null, rank: 45, notes: "Runs through pi with omarchy-models overlay pi" },
  agy: { displayName: "Antigravity", archPackage: "antigravity-cli", strategy: "acp", binary: "agy", accountHomeEnv: null, rank: 50, notes: "Verified ACP v1 init (image, audio, resume, http MCP)" },
  copilot: { displayName: "GitHub Copilot", archPackage: "github-copilot-cli", strategy: "acp", binary: "copilot", accountHomeEnv: null, rank: 55, notes: "Verified ACP v1 init (image, http+sse MCP)" },
  kilo: { displayName: "Kilo", archPackage: "kilocode-cli", strategy: "opencode", binary: "kilo", accountHomeEnv: null, rank: 60, notes: "OpenCode fork; shares flags/server shape (not installed; untested)" },
  "cursor-agent": { displayName: "Cursor CLI", archPackage: "cursor-cli", strategy: "headless-jsonl-candidate", binary: "cursor-agent", accountHomeEnv: null, rank: 70, notes: "Has stream-json + .cursor/mcp.json; logged out; no verified --tools \"\" or --strict-mcp-config" },
  dsh: { displayName: "DeepSeek Harness", archPackage: "deepseek-dsh", strategy: "headless-jsonl-candidate", binary: "dsh", accountHomeEnv: null, rank: 72, notes: "Has `dsh --profile headless --json --session-id --permission-mode`; needs MCP mediation test" },
  crush: { displayName: "Crush", archPackage: "crush-bin", strategy: "unsupported-tui-only", binary: "crush", accountHomeEnv: null, rank: 80, notes: "Has `crush run`, no verified JSON event stream or strict MCP isolation flag" },
  grok: { displayName: "Grok Build", archPackage: "grok-cli", strategy: "unsupported-tui-only", binary: "grok", accountHomeEnv: "GROK_HOME", rank: 90, notes: "Not installed; verify ACP or stream-json + tool-disable once installed" },
  openclaw: { displayName: "OpenClaw", archPackage: null, strategy: "unsupported-tui-only", binary: "openclaw", accountHomeEnv: null, rank: 91, notes: "Self-updating gateway runtime; unverified MCP mediation" },
  hermes: { displayName: "Hermes", archPackage: null, strategy: "unsupported-tui-only", binary: "hermes", accountHomeEnv: null, rank: 92, notes: "Self-updating runtime; unverified headless MCP contract" },
  ori: { displayName: "Ori", archPackage: "openrouter-ori", strategy: "unsupported-tui-only", binary: "ori", accountHomeEnv: null, rank: 93, notes: "Not installed; harness launcher (`ori code`)" },
  muse: { displayName: "Muse Code", archPackage: "muse-code", strategy: "unsupported-tui-only", binary: "muse", accountHomeEnv: null, rank: 94, notes: "Not installed; unverified headless MCP contract" },
  kimi: { displayName: "Kimi Code", archPackage: "kimi-code", strategy: "unsupported-tui-only", binary: "kimi", accountHomeEnv: null, rank: 95, notes: "Not installed; --prompt non-interactive only" },
  qwen: { displayName: "Qwen Code", archPackage: "qwen-code", strategy: "unsupported-tui-only", binary: "qwen", accountHomeEnv: null, rank: 96, notes: "Not installed; unverified headless MCP contract" },
  mcode: { displayName: "MiniMax Code", archPackage: "minimax-code", strategy: "unsupported-tui-only", binary: "mcode", accountHomeEnv: null, rank: 97, notes: "Not installed; permission flags in exec mode only" },
  freebuff: { displayName: "Freebuff", archPackage: "freebuff", strategy: "unsupported-tui-only", binary: "freebuff", accountHomeEnv: null, rank: 98, notes: "Not installed; no prompt or permission flags" },
  devin: { displayName: "Devin", archPackage: "devin-cli", strategy: "unsupported-tui-only", binary: "devin", accountHomeEnv: null, rank: 99, notes: "Not installed; unverified headless MCP contract" },
  amp: { displayName: "Amp", archPackage: "amp-cli", strategy: "unsupported-tui-only", binary: "amp", accountHomeEnv: null, rank: 100, notes: "Not installed; piped stdin / --execute mode" },
};
