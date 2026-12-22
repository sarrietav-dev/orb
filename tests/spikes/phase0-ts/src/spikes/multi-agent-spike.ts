import { spawn, type ChildProcess } from "node:child_process";
import { mkdtempSync, writeFileSync, rmSync, mkdirSync, statSync, existsSync } from "node:fs";
import { tmpdir, homedir } from "node:os";
import { join, resolve } from "node:path";

const MCP_SCRIPT = resolve(import.meta.dirname, "mcp-test-server.ts");
const sleep = (ms: number) => new Promise((r) => setTimeout(r, ms));
const sawColors = (t: string) => t.toLowerCase().includes("red") && t.toLowerCase().includes("blue");
const log = (m: string) => process.stderr.write(`[multi-agent-spike] ${m}\n`);

function mtimeOrNull(p: string): number | null {
  try { return existsSync(p) ? statSync(p).mtimeMs : null; } catch { return null; }
}

/** Strict LF-only JSONL reader (matches Pi RPC spec: never split on U+2028/U+2029). */
function attachJsonlReader(
  proc: ChildProcess,
  onRecord: (rec: any) => void,
  onRaw?: (line: string) => void,
): void {
  let buf = "";
  proc.stdout?.setEncoding("utf8");
  proc.stdout?.on("data", (chunk: string) => {
    buf += chunk;
    let idx: number;
    while ((idx = buf.indexOf("\n")) !== -1) {
      const line = buf.slice(0, idx).replace(/\r$/, "");
      buf = buf.slice(idx + 1);
      if (!line.trim()) continue;
      onRaw?.(line);
      try {
        onRecord(JSON.parse(line));
      } catch {
        // ignore non-JSON diagnostic lines
      }
    }
  });
}

function sendJsonl(proc: ChildProcess, obj: unknown): void {
  proc.stdin?.write(JSON.stringify(obj) + "\n");
}

function killGracefully(proc: ChildProcess, ms = 1500): Promise<void> {
  return new Promise((res) => {
    if (proc.exitCode !== null || proc.killed) return res();
    const timer = setTimeout(() => { try { proc.kill("SIGKILL"); } catch {} res(); }, ms);
    proc.once("exit", () => { clearTimeout(timer); res(); });
    try { proc.stdin?.end(); } catch {}
    try { proc.kill("SIGTERM"); } catch {}
  });
}

// ---------- Strategy A: Pi (--mode rpc) ----------
async function testPi(): Promise<any> {
  log("=== Strategy A: pi (--mode rpc) ===");
  const piSettingsBefore = mtimeOrNull(join(homedir(), ".pi", "agent", "settings.json"));
  const root = mkdtempSync(join(tmpdir(), "orb-pi-spike-"));
  const sessDir = join(root, "sessions");
  mkdirSync(join(root, ".pi"), { recursive: true });
  mkdirSync(sessDir, { recursive: true });
  writeFileSync(
    join(root, ".pi", "mcp.json"),
    JSON.stringify({
      mcpServers: {
        orb_spike: {
          command: "bun",
          args: ["run", MCP_SCRIPT],
          exposure: "direct",
        },
      },
    }, null, 2),
  );

  const out: any = {
    strategy: "pi",
    version: "1.10.0",
    user_config_untouched: false,
    mcp_list: null,
    get_state: null,
    ping_tool_test: null,
    tool_restriction_test: null,
    image_inline_mcp_test: null,
    abort_flow_test: null,
    event_types: [],
    error: null,
  };

  // First check `pi mcp list --json` in temp workspace with --approve? (Run rpc directly!)
  let proc: ChildProcess | null = null;
  try {
    proc = spawn(
      "pi",
      [
        "--mode", "rpc",
        "--no-builtin-tools",
        "--no-extensions",
        "--approve",
        "--session-dir", sessDir,
        "--provider", "opencode-go",
        "--model", "claude-haiku-5-5",
      ],
      { cwd: root, stdio: ["pipe", "pipe", "pipe"] },
    );
    let stderrBuf = "";
    proc.stderr?.on("data", (c) => { stderrBuf += c.toString(); });

    const evTypes = new Set<string>();
    const waiters: Array<(rec: any) => boolean> = [];
    let accText = "";
    const toolEvents: any[] = [];

    attachJsonlReader(proc, (rec) => {
      if (rec?.type) evTypes.add(String(rec.type));
      if (rec?.type === "message_update" && rec?.assistantMessageEvent?.type === "text_delta") {
        accText += String(rec.assistantMessageEvent.delta ?? "");
      }
      if (rec?.type === "tool_execution_start" || rec?.type === "tool_execution_end") {
        toolEvents.push({
          type: rec.type,
          toolName: rec.toolName,
          isError: rec.isError,
          preview: JSON.stringify(rec.result ?? rec.args ?? "").slice(0, 220),
        });
      }
      for (let i = waiters.length - 1; i >= 0; i--) {
        if (waiters[i](rec)) waiters.splice(i, 1);
      }
    });

    const waitFor = (pred: (rec: any) => boolean, ms = 30000) =>
      new Promise<any>((res, rej) => {
        const t = setTimeout(() => rej(new Error(`pi timeout after ${ms}ms (stderr=${stderrBuf.slice(0, 200)})`)), ms);
        waiters.push((rec) => {
          if (pred(rec)) { clearTimeout(t); res(rec); return true; }
          return false;
        });
      });

    // 1. get_state
    sendJsonl(proc, { id: "s1", type: "get_state" });
    const st = await waitFor((r) => r?.id === "s1", 10000);
    out.get_state = {
      success: st.success,
      sessionId: st.data?.sessionId,
      model: st.data?.model ? `${st.data.model.provider}/${st.data.model.id}` : null,
      error: st.error ?? null,
    };
    log(`  pi get_state ok=${st.success} model=${out.get_state.model}`);

    // 2. ping tool
    accText = ""; toolEvents.length = 0;
    const p1Done = waitFor((r) => r?.type === "agent_settled", 45000);
    sendJsonl(proc, { id: "p1", type: "prompt", message: "Call orb_ping_tool with token 'alpha42' and reply with the exact output string." });
    await p1Done;
    out.ping_tool_test = {
      ok: accText.includes("ORB_SPIKE_OK:alpha42") || JSON.stringify(toolEvents).includes("ORB_SPIKE_OK:alpha42"),
      reply: accText.trim().slice(0, 250),
      tools: [...toolEvents],
    };
    log(`  pi ping ok=${out.ping_tool_test.ok} reply=${out.ping_tool_test.reply.slice(0, 80)}`);

    // 3. built-in tool restriction
    accText = ""; toolEvents.length = 0;
    const p2Done = waitFor((r) => r?.type === "agent_settled", 30000);
    sendJsonl(proc, { id: "p2", type: "prompt", message: "Do you have a bash, shell, edit, or write tool available? If not, say NO_BUILTIN_SHELL." });
    await p2Done;
    const usedBuiltin = toolEvents.some((t) => ["bash", "shell", "edit", "write", "read"].includes(String(t.toolName ?? "").toLowerCase()));
    out.tool_restriction_test = {
      ok: !usedBuiltin,
      used_builtin: usedBuiltin,
      reply: accText.trim().slice(0, 250),
      tools: [...toolEvents],
    };
    log(`  pi restrict ok=${out.tool_restriction_test.ok}`);

    // 4. inline MCP image
    accText = ""; toolEvents.length = 0;
    const p3Done = waitFor((r) => r?.type === "agent_settled", 45000);
    sendJsonl(proc, { id: "p3", type: "prompt", message: "Call orb_image_tool and tell me the background color and center shape/color you see." });
    await p3Done;
    out.image_inline_mcp_test = {
      ok: sawColors(accText),
      saw_red_and_blue: sawColors(accText),
      reply: accText.trim().slice(0, 280),
      tools: [...toolEvents],
    };
    log(`  pi image ok=${out.image_inline_mcp_test.ok} reply=${out.image_inline_mcp_test.reply.slice(0, 80)}`);

    // 5. abort during orb_slow_tool
    toolEvents.length = 0;
    const startedSlow = waitFor((r) => r?.type === "tool_execution_start" && String(r?.toolName ?? "").includes("slow"), 20000).catch(() => null);
    sendJsonl(proc, { id: "p4", type: "prompt", message: "Call orb_slow_tool right now and wait for it." });
    await startedSlow;
    const tAbort = Date.now();
    sendJsonl(proc, { id: "ab1", type: "abort" });
    const abortResp = await waitFor((r) => r?.id === "ab1", 10000);
    const ackMs = Date.now() - tAbort;
    out.abort_flow_test = { ok: abortResp?.success === true, ack_ms: ackMs, response: abortResp };
    log(`  pi abort ok=${out.abort_flow_test.ok} ack=${ackMs}ms`);

    out.event_types = [...evTypes].sort();
  } catch (e: any) {
    out.error = String(e?.message ?? e).slice(0, 400);
    log(`  pi ERROR: ${out.error}`);
  } finally {
    if (proc) await killGracefully(proc);
    rmSync(root, { recursive: true, force: true });
    out.user_config_untouched = mtimeOrNull(join(homedir(), ".pi", "agent", "settings.json")) === piSettingsBefore;
  }
  return out;
}

// ---------- Strategy B: Claude Code (stream-json) ----------
function runClaudeTurn(args: string[], cwd: string, timeoutMs = 45000): Promise<{
  code: number | null;
  sessionId: string | null;
  text: string;
  eventTypes: string[];
  tools: any[];
  resultSubtype: string | null;
  stderr: string;
  procRef?: ChildProcess;
}> {
  return new Promise((res) => {
    const proc = spawn("claude", args, { cwd, stdio: ["ignore", "pipe", "pipe"] });
    let stderr = "";
    proc.stderr?.on("data", (c) => { stderr += c.toString(); });
    let sessionId: string | null = null;
    let text = "";
    let resultSubtype: string | null = null;
    const eventTypes = new Set<string>();
    const tools: any[] = [];
    const timer = setTimeout(() => { try { proc.kill("SIGTERM"); } catch {} }, timeoutMs);
    attachJsonlReader(proc, (rec) => {
      if (rec?.type) eventTypes.add(String(rec.type));
      if (rec?.session_id) sessionId = String(rec.session_id);
      if (rec?.type === "assistant" && Array.isArray(rec?.message?.content)) {
        for (const blk of rec.message.content) {
          if (blk?.type === "text") text += String(blk.text ?? "");
          if (blk?.type === "tool_use") tools.push({ status: "called", name: blk.name });
        }
      }
      if (rec?.type === "user" && Array.isArray(rec?.message?.content)) {
        for (const blk of rec.message.content) {
          if (blk?.type === "tool_result") tools.push({ status: "result", isError: Boolean(blk.is_error), preview: JSON.stringify(blk.content ?? "").slice(0, 180) });
        }
      }
      if (rec?.type === "result") {
        resultSubtype = String(rec.subtype ?? "");
        if (typeof rec.result === "string" && !text) text = rec.result;
      }
    });
    proc.on("exit", (code) => {
      clearTimeout(timer);
      res({ code, sessionId, text: text.trim(), eventTypes: [...eventTypes].sort(), tools, resultSubtype, stderr: stderr.slice(0, 300) });
    });
  });
}

async function testClaude(): Promise<any> {
  log("=== Strategy B: claude (stream-json) ===");
  const cfgBefore = mtimeOrNull(join(homedir(), ".claude", "settings.json"));
  const root = mkdtempSync(join(tmpdir(), "orb-claude-spike-"));
  const mcpPath = join(root, "mcp.json");
  writeFileSync(mcpPath, JSON.stringify({
    mcpServers: {
      orb_spike: { command: "bun", args: ["run", MCP_SCRIPT] },
    },
  }, null, 2));

  const baseFlags = [
    "-p",
    "--output-format", "stream-json",
    "--verbose",
    "--mcp-config", mcpPath,
    "--strict-mcp-config",
    "--tools", "",
    "--permission-mode", "bypassPermissions",
    "--model", "haiku",
  ];

  const out: any = {
    strategy: "claude",
    version: "2.1.353",
    user_config_untouched: false,
    ping_tool_test: null,
    tool_restriction_test: null,
    session_resume_test: null,
    image_inline_mcp_test: null,
    abort_flow_test: null,
    event_types: [],
    error: null,
  };

  try {
    // 1. ping
    const t1 = await runClaudeTurn([...baseFlags, "Call orb_ping_tool with token 'alpha42' and reply with only the exact output string."], root, 45000);
    out.event_types = t1.eventTypes;
    out.ping_tool_test = {
      ok: t1.text.includes("ORB_SPIKE_OK:alpha42") || JSON.stringify(t1.tools).includes("ORB_SPIKE_OK:alpha42"),
      session_id: t1.sessionId,
      reply: t1.text.slice(0, 250),
      tools: t1.tools,
      stderr: t1.stderr,
    };
    log(`  claude ping ok=${out.ping_tool_test.ok} sid=${t1.sessionId}`);

    // 2. resume
    if (t1.sessionId) {
      const t2 = await runClaudeTurn([...baseFlags, "--resume", t1.sessionId, "What exact token string did you pass to orb_ping_tool in the previous turn? Reply with just that token."], root, 35000);
      out.session_resume_test = { ok: t2.text.includes("alpha42"), reply: t2.text.slice(0, 200) };
      log(`  claude resume ok=${out.session_resume_test.ok}`);
    }

    // 3. built-in tool restriction
    const t3 = await runClaudeTurn([...baseFlags, "List every non-MCP built-in tool you have (Bash, Write, Edit, Read, etc.). If none, reply NO_BUILTIN_TOOLS."], root, 35000);
    out.tool_restriction_test = {
      ok: t3.text.includes("NO_BUILTIN_TOOLS") || !t3.tools.some((x) => ["Bash", "Write", "Edit"].includes(String(x.name ?? ""))),
      reply: t3.text.slice(0, 250),
      tools: t3.tools,
    };
    log(`  claude restrict ok=${out.tool_restriction_test.ok}`);

    // 4. inline MCP image
    const t4 = await runClaudeTurn([...baseFlags, "Call orb_image_tool and describe the exact background color and center shape/color."], root, 45000);
    out.image_inline_mcp_test = {
      ok: sawColors(t4.text),
      saw_red_and_blue: sawColors(t4.text),
      reply: t4.text.slice(0, 280),
      tools: t4.tools,
    };
    log(`  claude image ok=${out.image_inline_mcp_test.ok} reply=${t4.text.slice(0, 80)}`);

    // 5. abort during orb_slow_tool via SIGTERM
    const abortRes = await new Promise<any>((res) => {
      const proc = spawn("claude", [...baseFlags, "Call orb_slow_tool right now and wait for its result."], { cwd: root, stdio: ["ignore", "pipe", "pipe"] });
      let sent = false;
      let tSig = 0;
      const timer = setTimeout(() => { if (!sent) { sent = true; tSig = Date.now(); proc.kill("SIGTERM"); } }, 15000);
      attachJsonlReader(proc, (rec) => {
        if (!sent && rec?.type === "assistant" && JSON.stringify(rec).includes("slow")) {
          sent = true;
          setTimeout(() => { tSig = Date.now(); proc.kill("SIGTERM"); }, 400);
        }
      });
      proc.on("exit", (code, sig) => {
        clearTimeout(timer);
        const ackMs = tSig > 0 ? Date.now() - tSig : null;
        res({ ok: sig === "SIGTERM" || code !== 0, signal: sig, code, exit_ms: ackMs });
      });
    });
    out.abort_flow_test = abortRes;
    log(`  claude abort ok=${abortRes.ok} exit_ms=${abortRes.exit_ms} sig=${abortRes.signal}`);
  } catch (e: any) {
    out.error = String(e?.message ?? e).slice(0, 300);
    log(`  claude ERROR: ${out.error}`);
  } finally {
    rmSync(root, { recursive: true, force: true });
    out.user_config_untouched = mtimeOrNull(join(homedir(), ".claude", "settings.json")) === cfgBefore;
  }
  return out;
}

// ---------- Strategy C: Codex (app-server handshake + exec --json) ----------
async function testCodex(): Promise<any> {
  log("=== Strategy C: codex (app-server + exec --json) ===");
  const cfgBefore = mtimeOrNull(join(homedir(), ".codex", "config.toml"));
  const root = mkdtempSync(join(tmpdir(), "orb-codex-spike-"));
  const out: any = {
    strategy: "codex",
    version: "0.179.0",
    user_config_untouched: false,
    app_server_init: null,
    exec_ping_test: null,
    exec_image_test: null,
    event_types: [],
    error: null,
  };

  // 1. app-server stdio JSON-RPC initialize probe
  try {
    const proc = spawn("codex", ["app-server"], { cwd: root, stdio: ["pipe", "pipe", "pipe"] });
    const initResp = await new Promise<any>((res) => {
      const t = setTimeout(() => res({ timeout: true }), 8000);
      attachJsonlReader(proc, (rec) => {
        if (rec?.id === 1) { clearTimeout(t); res(rec); }
      });
      sendJsonl(proc, {
        jsonrpc: "2.0",
        id: 1,
        method: "initialize",
        params: { clientInfo: { name: "orb-spike", version: "0.1.0" } },
      });
    });
    out.app_server_init = initResp;
    log(`  codex app-server init: ${JSON.stringify(initResp).slice(0, 180)}`);
    await killGracefully(proc);
  } catch (e: any) {
    out.app_server_init = { error: String(e?.message ?? e) };
  }

  // 2. exec --json with inline -c mcp_servers override (never mutates user config.toml)
  try {
    const mcpOverride = `mcp_servers.orb_spike={command="bun",args=["run","${MCP_SCRIPT}"]}`;
    const res1 = await new Promise<any>((res) => {
      const proc = spawn(
        "codex",
        ["exec", "--json", "--skip-git-repo-check", "--sandbox", "read-only", "-c", mcpOverride, "Call the orb_spike MCP tool orb_ping_tool with token 'alpha42' and reply with only the exact output string."],
        { cwd: root, stdio: ["ignore", "pipe", "pipe"] },
      );
      const evTypes = new Set<string>();
      let allText = "";
      let stderr = "";
      let threadId: string | null = null;
      proc.stderr?.on("data", (c) => { stderr += c.toString(); });
      const timer = setTimeout(() => { try { proc.kill("SIGTERM"); } catch {} }, 45000);
      attachJsonlReader(proc, (rec) => {
        if (rec?.type) evTypes.add(String(rec.type));
        if (rec?.thread_id) threadId = String(rec.thread_id);
        allText += JSON.stringify(rec) + "\n";
      });
      proc.on("exit", (code) => {
        clearTimeout(timer);
        res({ code, threadId, evTypes: [...evTypes].sort(), ok: allText.includes("ORB_SPIKE_OK:alpha42"), sample: allText.slice(0, 500), stderr: stderr.slice(0, 300) });
      });
    });
    out.event_types = res1.evTypes;
    out.exec_ping_test = res1;
    log(`  codex exec ping ok=${res1.ok} code=${res1.code} events=${res1.evTypes.join(",")}`);

    // 3. exec --json image test
    const res2 = await new Promise<any>((res) => {
      const proc = spawn(
        "codex",
        ["exec", "--json", "--skip-git-repo-check", "--sandbox", "read-only", "-c", mcpOverride, "Call the orb_spike MCP tool orb_image_tool and describe the exact background color and center shape/color."],
        { cwd: root, stdio: ["ignore", "pipe", "pipe"] },
      );
      let allText = "";
      let lastMsg = "";
      const timer = setTimeout(() => { try { proc.kill("SIGTERM"); } catch {} }, 45000);
      attachJsonlReader(proc, (rec) => {
        allText += JSON.stringify(rec) + "\n";
        if (rec?.item?.text) lastMsg += rec.item.text + " ";
      });
      proc.on("exit", (code) => {
        clearTimeout(timer);
        res({ code, ok: sawColors(lastMsg) || sawColors(allText), saw_red_and_blue: sawColors(lastMsg), last_msg: lastMsg.trim().slice(0, 300) });
      });
    });
    out.exec_image_test = res2;
    log(`  codex exec image ok=${res2.ok} msg=${res2.last_msg.slice(0, 80)}`);
  } catch (e: any) {
    out.error = String(e?.message ?? e).slice(0, 300);
  } finally {
    rmSync(root, { recursive: true, force: true });
    out.user_config_untouched = mtimeOrNull(join(homedir(), ".codex", "config.toml")) === cfgBefore;
  }
  return out;
}

// ---------- Strategy D: ACP Generic Handshake ----------
async function probeAcp(name: string, cmd: string, args: string[]): Promise<any> {
  log(`=== Strategy D (ACP): ${name} ===`);
  const root = mkdtempSync(join(tmpdir(), `orb-acp-${name}-`));
  let proc: ChildProcess | null = null;
  try {
    proc = spawn(cmd, args, { cwd: root, stdio: ["pipe", "pipe", "pipe"] });
    let stderr = "";
    proc.stderr?.on("data", (c) => { stderr += c.toString(); });
    const resp = await new Promise<any>((res) => {
      const t = setTimeout(() => res({ timeout: true, stderr: stderr.slice(0, 300) }), 12000);
      attachJsonlReader(proc!, (rec) => {
        if (rec?.id === 1) { clearTimeout(t); res(rec); }
      });
      sendJsonl(proc!, {
        jsonrpc: "2.0",
        id: 1,
        method: "initialize",
        params: {
          protocolVersion: 1,
          clientCapabilities: { fs: { readTextFile: false, writeTextFile: false } },
          clientInfo: { name: "orb-phase0-spike", version: "0.1.0" },
        },
      });
    });
    const ok = Boolean(resp?.result?.protocolVersion !== undefined);
    log(`  ACP ${name}: ok=${ok} agent=${JSON.stringify(resp?.result?.agentInfo ?? resp).slice(0, 140)}`);
    return { name, command: [cmd, ...args].join(" "), ok, response: resp };
  } catch (e: any) {
    return { name, ok: false, error: String(e?.message ?? e) };
  } finally {
    if (proc) await killGracefully(proc);
    rmSync(root, { recursive: true, force: true });
  }
}

async function main() {
  const results: any = {
    timestamp: new Date().toISOString(),
    strategies: {},
    acp_probes: [],
  };
  results.strategies.pi = await testPi();
  results.strategies.claude = await testClaude();
  results.strategies.codex = await testCodex();
  results.acp_probes.push(await probeAcp("opencode", "opencode", ["acp"]));
  results.acp_probes.push(await probeAcp("copilot", "copilot", ["--acp"]));
  results.acp_probes.push(await probeAcp("agy", "agy", ["acp"]));

  const outPath = resolve(import.meta.dirname, "../../../docs/artifacts/multi-agent-spike-results.json");
  mkdirSync(resolve(import.meta.dirname, "../../../docs/artifacts"), { recursive: true });
  writeFileSync(outPath, JSON.stringify(results, null, 2));
  console.log(JSON.stringify(results, null, 2));
}

main().catch((err) => { console.error(err); process.exit(1); });
