/**
 * Pluggable AgentBackend contract for Orb's host runtime.
 *
 * OpenCode is no longer assumed to be installed on every Omarchy machine.
 * On Omarchy, `pi` is the only base-package agent guaranteed present (and runs
 * `local` models via `omarchy-models overlay pi`), while `claude`, `codex`,
 * `opencode`, `agy`, `copilot`, `cursor-agent`, etc. may be installed per user.
 */

export type AgentBackendId = "pi" | "opencode" | "claude" | "codex" | "acp";

export type AgentStrategyFamily = AgentBackendId | "unsupported-tui-only";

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
  /** Attaches Orb's mediated stdio MCP server without mutating global user config. */
  mcpStdio: boolean;
  /** Forwards inline MCP `image` content blocks to vision-capable models. */
  mcpInlineImages: boolean;
  /** Can disable/remove built-in shell/edit/write tools so actions stay mediated. */
  builtInToolDisable: boolean;
  /** Has a native approval/permission callback API (in addition to MCP-layer gating). */
  nativeApprovalApi: boolean;
  /** Has an explicit programmatic abort/interrupt command. */
  nativeAbort: boolean;
  /** Supports resuming a prior session by ID across turns/reconnects. */
  sessionResume: boolean;
  /** Supports Omarchy local-model launch overlays (`omarchy-models overlay pi`). */
  localModelOverlay: boolean;
}

export interface DiscoveredAgent {
  omarchyId: OmarchyAgentId;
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
 * Maps every curated Omarchy agent ID (from `/usr/share/omarchy/bin/omarchy-default-agent`)
 * to an Orb strategy family.
 */
export const OMARCHY_AGENT_STRATEGIES: Record<
  OmarchyAgentId,
  { strategy: AgentStrategyFamily; binary: string; accountHomeEnv: string | null; rank: number; notes: string }
> = {
  opencode: { strategy: "opencode", binary: "opencode", accountHomeEnv: null, rank: 10, notes: "Tier 1: verified v2.6.6 HTTP/SSE + Basic Auth + Code Mode MCP + acp" },
  claude: { strategy: "claude", binary: "claude", accountHomeEnv: "CLAUDE_CONFIG_DIR", rank: 20, notes: "Tier 1: stream-json + --tools \"\" + --strict-mcp-config" },
  codex: { strategy: "codex", binary: "codex", accountHomeEnv: "CODEX_HOME", rank: 30, notes: "Tier 1: exec --json / app-server JSON-RPC + inline -c mcp_servers" },
  pi: { strategy: "pi", binary: "pi", accountHomeEnv: null, rank: 40, notes: "Base Omarchy guarantee: --mode rpc + --no-builtin-tools + .pi/mcp.json" },
  local: { strategy: "pi", binary: "pi", accountHomeEnv: null, rank: 45, notes: "Runs through pi with omarchy-models overlay pi" },
  agy: { strategy: "acp", binary: "agy", accountHomeEnv: null, rank: 50, notes: "ACP stdio server (agy acp) and stream-json print mode" },
  copilot: { strategy: "acp", binary: "copilot", accountHomeEnv: null, rank: 55, notes: "ACP stdio server (copilot --acp)" },
  kilo: { strategy: "opencode", binary: "kilo", accountHomeEnv: null, rank: 60, notes: "Built on OpenCode; shares flags/server shape (untested)" },
  "cursor-agent": { strategy: "unsupported-tui-only", binary: "cursor-agent", accountHomeEnv: null, rank: 70, notes: "Has --output-format stream-json; needs MCP/tool-disable validation" },
  omp: { strategy: "pi", binary: "omp", accountHomeEnv: null, rank: 75, notes: "Oh My Pi; evaluate Pi RPC compatibility (untested)" },
  grok: { strategy: "unsupported-tui-only", binary: "grok", accountHomeEnv: "GROK_HOME", rank: 90, notes: "Not installed; unverified headless MCP contract" },
  openclaw: { strategy: "unsupported-tui-only", binary: "openclaw", accountHomeEnv: null, rank: 91, notes: "Gateway-managed runtime; unverified MCP mediation" },
  hermes: { strategy: "unsupported-tui-only", binary: "hermes", accountHomeEnv: null, rank: 92, notes: "Not installed; unverified headless MCP contract" },
  crush: { strategy: "unsupported-tui-only", binary: "crush", accountHomeEnv: null, rank: 93, notes: "Not installed; unverified headless MCP contract" },
  ori: { strategy: "unsupported-tui-only", binary: "ori", accountHomeEnv: null, rank: 94, notes: "Harness launcher (`ori code`); unverified" },
  muse: { strategy: "unsupported-tui-only", binary: "muse", accountHomeEnv: null, rank: 95, notes: "Not installed; unverified headless MCP contract" },
  kimi: { strategy: "unsupported-tui-only", binary: "kimi", accountHomeEnv: null, rank: 96, notes: "Not installed; --prompt non-interactive only" },
  qwen: { strategy: "unsupported-tui-only", binary: "qwen", accountHomeEnv: null, rank: 97, notes: "Not installed; unverified headless MCP contract" },
  dsh: { strategy: "unsupported-tui-only", binary: "dsh", accountHomeEnv: null, rank: 98, notes: "Web UI only; no starting prompt flag" },
  mcode: { strategy: "unsupported-tui-only", binary: "mcode", accountHomeEnv: null, rank: 99, notes: "Not installed; unverified" },
  freebuff: { strategy: "unsupported-tui-only", binary: "freebuff", accountHomeEnv: null, rank: 100, notes: "No prompt or permission flags" },
  devin: { strategy: "unsupported-tui-only", binary: "devin", accountHomeEnv: null, rank: 101, notes: "Not installed; unverified" },
  amp: { strategy: "unsupported-tui-only", binary: "amp", accountHomeEnv: null, rank: 102, notes: "Not installed; piped stdin prompt" },
};
