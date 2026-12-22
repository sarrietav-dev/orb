import { execFileSync } from "node:child_process";
import { existsSync, readFileSync } from "node:fs";
import { homedir } from "node:os";
import { join } from "node:path";
import {
  OMARCHY_AGENT_STRATEGIES,
  type DiscoveredAgent,
  type OllamaModelInfo,
  type OllamaStatus,
  type OmarchyAgentId,
} from "./types.ts";

function runQuiet(cmd: string, args: string[], timeoutMs = 4000): string | null {
  try {
    return execFileSync(cmd, args, {
      encoding: "utf8",
      stdio: ["ignore", "pipe", "ignore"],
      timeout: timeoutMs,
    }).trim();
  } catch {
    return null;
  }
}

function readOmarchyDefault(): { agent: string | null; localModel: string | null } {
  const fromCli = runQuiet("omarchy", ["default", "agent"]);
  const defaultFile = join(homedir(), ".config", "omarchy", "defaults", "agent");
  const localFile = join(homedir(), ".config", "omarchy", "defaults", "local-model");
  const agent =
    fromCli && fromCli.length > 0
      ? fromCli
      : existsSync(defaultFile)
        ? readFileSync(defaultFile, "utf8").trim() || null
        : null;
  const localModel = existsSync(localFile)
    ? readFileSync(localFile, "utf8").trim() || null
    : null;
  return { agent, localModel };
}

function probeBinary(binary: string): { path: string | null; version: string | null } {
  const binPath = runQuiet("which", [binary], 1500);
  if (!binPath) return { path: null, version: null };
  const ver = runQuiet(binPath, ["--version"], 4000);
  return { path: binPath, version: ver ? ver.split("\n")[0].trim() : null };
}

function resolveAccountHome(omarchyId: OmarchyAgentId, envName: string | null): string | null {
  if (!envName) return null;
  const fromEnv = process.env[envName];
  if (fromEnv) return fromEnv;
  const fromOmarchy = runQuiet("omarchy-agent-account-home", [omarchyId], 2000);
  return fromOmarchy && fromOmarchy.length > 0 ? fromOmarchy : null;
}

function probeOllama(): OllamaStatus {
  const binPath = runQuiet("which", ["ollama"], 1500);
  if (!binPath) return { installed: false, version: null, models: [] };
  const ver = runQuiet(binPath, ["--version"], 3000);
  const listOut = runQuiet(binPath, ["list"], 4000) ?? "";
  const models: OllamaModelInfo[] = [];
  for (const line of listOut.split("\n").slice(1)) {
    const parts = line.trim().split(/\s+/);
    if (parts.length < 4) continue;
    const name = parts[0];
    const size = `${parts[2]} ${parts[3]}`;
    const showOut = runQuiet(binPath, ["show", name], 4000) ?? "";
    const caps: string[] = [];
    let inCaps = false;
    for (const sLine of showOut.split("\n")) {
      if (sLine.trim() === "Capabilities") { inCaps = true; continue; }
      if (inCaps) {
        if (/^\s{2}\S/.test(sLine) && !sLine.startsWith("    ")) break;
        const tok = sLine.trim().split(/\s+/)[0];
        if (tok && ["completion", "tools", "thinking", "vision", "embedding"].includes(tok)) {
          caps.push(tok);
        }
      }
    }
    models.push({
      name,
      size,
      capabilities: caps,
      visionCapable: caps.includes("vision"),
      toolsCapable: caps.includes("tools"),
    });
  }
  return { installed: true, version: ver, models };
}

export interface DiscoveryReport {
  omarchyDefaultAgent: string | null;
  omarchyLocalModel: string | null;
  orbOverride: string | null;
  selected: DiscoveredAgent | null;
  selectionReason: string;
  ollama: OllamaStatus;
  agents: DiscoveredAgent[];
}

export function discoverOmarchyAgents(orbOverride = process.env.ORB_AGENT ?? null): DiscoveryReport {
  const { agent: defaultAgent, localModel } = readOmarchyDefault();
  const agents: DiscoveredAgent[] = [];

  for (const [rawId, meta] of Object.entries(OMARCHY_AGENT_STRATEGIES)) {
    const omarchyId = rawId as OmarchyAgentId;
    const { path: binaryPath, version } = probeBinary(meta.binary);
    const installed = binaryPath !== null;
    const accountHome = installed ? resolveAccountHome(omarchyId, meta.accountHomeEnv) : null;
    agents.push({
      omarchyId,
      displayName: meta.displayName,
      archPackage: meta.archPackage,
      strategy: meta.strategy,
      binary: meta.binary,
      installed,
      version,
      binaryPath,
      isOmarchyDefault: defaultAgent === omarchyId,
      accountHomeEnv: meta.accountHomeEnv,
      accountHome,
      localModelOverlay: omarchyId === "local" ? localModel : null,
      rank: meta.rank,
      notes: meta.notes,
    });
  }

  agents.sort((a, b) => a.rank - b.rank);

  const tierReady = (a: DiscoveredAgent) =>
    a.installed &&
    a.strategy !== "unsupported-tui-only" &&
    a.strategy !== "headless-jsonl-candidate";

  let selected: DiscoveredAgent | null = null;
  let selectionReason = "no supported agent installed";

  if (orbOverride) {
    const match = agents.find((a) => a.omarchyId === orbOverride && tierReady(a));
    if (match) {
      selected = match;
      selectionReason = `explicit ORB_AGENT=${orbOverride}`;
    }
  }

  if (!selected && defaultAgent) {
    const match = agents.find((a) => a.omarchyId === defaultAgent && tierReady(a));
    if (match) {
      selected = match;
      selectionReason = `matches omarchy default agent (${defaultAgent})`;
    }
  }

  if (!selected) {
    const fallback = agents.find(tierReady) ?? null;
    if (fallback) {
      selected = fallback;
      selectionReason = `ranked fallback (${fallback.omarchyId} -> ${fallback.strategy})`;
    }
  }

  return {
    omarchyDefaultAgent: defaultAgent,
    omarchyLocalModel: localModel,
    orbOverride,
    selected,
    selectionReason,
    ollama: probeOllama(),
    agents,
  };
}

if (import.meta.main) {
  console.log(JSON.stringify(discoverOmarchyAgents(), null, 2));
}
