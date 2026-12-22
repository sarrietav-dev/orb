import { execFileSync } from "node:child_process";
import { existsSync, readFileSync } from "node:fs";
import { homedir } from "node:os";
import { join } from "node:path";
import {
  OMARCHY_AGENT_STRATEGIES,
  type DiscoveredAgent,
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
  // Avoid triggering mise auto-install shims by checking version with a short timeout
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

export interface DiscoveryReport {
  omarchyDefaultAgent: string | null;
  omarchyLocalModel: string | null;
  orbOverride: string | null;
  selected: DiscoveredAgent | null;
  selectionReason: string;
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

  const usable = (a: DiscoveredAgent) => a.installed && a.strategy !== "unsupported-tui-only";

  let selected: DiscoveredAgent | null = null;
  let selectionReason = "no supported agent installed";

  if (orbOverride) {
    const match = agents.find((a) => a.omarchyId === orbOverride && usable(a));
    if (match) {
      selected = match;
      selectionReason = `explicit ORB_AGENT=${orbOverride}`;
    }
  }

  if (!selected && defaultAgent) {
    const match = agents.find((a) => a.omarchyId === defaultAgent && usable(a));
    if (match) {
      selected = match;
      selectionReason = `matches omarchy default agent (${defaultAgent})`;
    }
  }

  if (!selected) {
    const fallback = agents.find(usable) ?? null;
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
    agents,
  };
}

if (import.meta.main) {
  const report = discoverOmarchyAgents();
  console.log(JSON.stringify(report, null, 2));
}
