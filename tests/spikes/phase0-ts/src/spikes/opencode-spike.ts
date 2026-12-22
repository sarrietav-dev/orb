import { spawn, type ChildProcess } from "node:child_process";
import { mkdtempSync, writeFileSync, rmSync, statSync, mkdirSync } from "node:fs";
import { tmpdir, homedir } from "node:os";
import { join, resolve } from "node:path";
import net from "node:net";

// Focused, reliable OpenCode v2.6.6 spike verifying:
// 1. Scoped config isolation (user ~/.config/opencode untouched)
// 2. Local MCP stdio server connected (GET /api/mcp -> status: "connected")
// 3. Tool invocation via OpenCode v2.6.6 Code-Mode / search wrapper + session resume
// 4. Built-in shell/bash/write/edit denial
// 5. Image handoff: inline MCP image block vs private 0600 file path fallback
// 6. Permission create/list/reply (reject + once) API contract
// 7. Interrupt/abort latency during slow tool execution

function getFreePort(): Promise<number> {
  return new Promise((res, rej) => {
    const s = net.createServer();
    s.listen(0, "127.0.0.1", () => {
      const addr = s.address();
      if (!addr || typeof addr === "string") return rej(new Error("no port"));
      const p = addr.port;
      s.close(() => res(p));
    });
  });
}

function sleep(ms: number): Promise<void> {
  return new Promise((r) => setTimeout(r, ms));
}

function startServe(workDir: string, cfgDir: string, port: number): Promise<{ proc: ChildProcess; password: string }> {
  return new Promise((res, rej) => {
    const proc = spawn("opencode", ["serve", "--hostname", "127.0.0.1", "--port", String(port)], {
      cwd: workDir,
      env: { ...process.env, OPENCODE_CONFIG_DIR: cfgDir },
      stdio: ["ignore", "pipe", "pipe"],
    });
    let out = "";
    let resolved = false;
    const timer = setTimeout(() => { if (!resolved) rej(new Error(`timeout: ${out}`)); }, 15000);
    const onData = (chunk: Buffer) => {
      out += chunk.toString("utf8");
      const m = out.match(/server password (\S+)/);
      if (m && !resolved) { resolved = true; clearTimeout(timer); res({ proc, password: m[1] }); }
    };
    proc.stdout?.on("data", onData);
    proc.stderr?.on("data", onData);
    proc.on("exit", (code) => { if (!resolved) { clearTimeout(timer); rej(new Error(`exit ${code}: ${out}`)); } });
  });
}

function apiClient(baseUrl: string, password: string) {
  const auth = "Basic " + Buffer.from(`opencode:${password}`).toString("base64");
  async function req(method: string, path: string, body?: unknown): Promise<any> {
    const r = await fetch(`${baseUrl}${path}`, {
      method,
      headers: { Authorization: auth, ...(body !== undefined ? { "Content-Type": "application/json" } : {}) },
      body: body !== undefined ? JSON.stringify(body) : undefined,
    });
    const text = await r.text();
    if (!r.ok) throw new Error(`${method} ${path} -> HTTP ${r.status}: ${text.slice(0, 400)}`);
    return text ? JSON.parse(text) : null;
  }
  return { req, auth };
}

function sawColors(text: string): boolean {
  const t = text.toLowerCase();
  return t.includes("red") && t.includes("blue");
}

function log(m: string) { process.stderr.write(`[oc-spike] ${m}\n`); }

async function main() {
  const userCfgPath = join(homedir(), ".config", "opencode", "opencode.json");
  const cfgMtimeBefore = statSync(userCfgPath).mtimeMs;
  const tmpRoot = mkdtempSync(join(tmpdir(), "orb-oc2-"));
  const workDir = join(tmpRoot, "work");
  const cfgDir = join(tmpRoot, "cfg");
  mkdirSync(workDir, { recursive: true });
  mkdirSync(cfgDir, { recursive: true });

  const mcpScript = resolve(import.meta.dirname, "mcp-test-server.ts");
  const scopedConfig = {
    $schema: "https://opencode.ai/config.json",
    mcp: {
      orb_spike: { type: "local", command: ["bun", "run", mcpScript], enabled: true },
    },
    permission: {
      bash: "deny",
      shell: "deny",
      write: "deny",
      edit: "deny",
      orb_spike_orb_gated_tool: "ask",
    },
  };
  writeFileSync(join(cfgDir, "opencode.json"), JSON.stringify(scopedConfig, null, 2));
  writeFileSync(join(workDir, "opencode.json"), JSON.stringify(scopedConfig, null, 2));

  const port = await getFreePort();
  const baseUrl = `http://127.0.0.1:${port}`;
  const { proc, password } = await startServe(workDir, cfgDir, port);
  const api = apiClient(baseUrl, password);

  const eventCounts: Record<string, number> = {};
  const samplePayloads: Record<string, unknown> = {};
  type Listener = (evType: string, payload: any) => void;
  const listeners = new Set<Listener>();
  const sseAbort = new AbortController();
  const sseTask = (async () => {
    try {
      const r = await fetch(`${baseUrl}/api/event`, {
        headers: { Authorization: api.auth, Accept: "text/event-stream" },
        signal: sseAbort.signal,
      });
      if (!r.body) return;
      const dec = new TextDecoder();
      let buf = "";
      for await (const chunk of r.body as any) {
        buf += dec.decode(chunk, { stream: true });
        let idx: number;
        while ((idx = buf.indexOf("\n\n")) !== -1) {
          const block = buf.slice(0, idx);
          buf = buf.slice(idx + 2);
          const dataLine = block.split("\n").find((l) => l.startsWith("data:"));
          if (!dataLine) continue;
          let parsed: any = null;
          try { parsed = JSON.parse(dataLine.slice(5).trim()); } catch { continue; }
          const evName = String(parsed?.type ?? "message");
          eventCounts[evName] = (eventCounts[evName] ?? 0) + 1;
          if (!samplePayloads[evName] && [
            "session.execution.started", "session.execution.succeeded",
            "session.execution.failed", "session.execution.interrupted",
            "session.tool.called", "session.tool.success", "session.tool.failed",
            "mcp.status.changed", "session.retry.scheduled", "permission.requested", "permission.replied",
          ].includes(evName)) {
            samplePayloads[evName] = JSON.parse(JSON.stringify(parsed).slice(0, 800));
          }
          for (const l of listeners) l(evName, parsed);
        }
      }
    } catch {}
  })();

  async function runTurn(sid: string, text: string, timeoutMs = 60000) {
    const t0 = Date.now();
    let accText = "";
    const tools: any[] = [];
    const evs: string[] = [];
    let retries = 0;
    return await new Promise<{ ok: boolean; terminal: string; text: string; tools: any[]; evs: string[]; retries: number; ms: number }>((resolveTurn) => {
      let done = false;
      const finish = (terminal: string) => {
        if (done) return;
        done = true;
        clearTimeout(timer);
        listeners.delete(onEv);
        resolveTurn({ ok: terminal === "session.execution.succeeded", terminal, text: accText.trim(), tools, evs, retries, ms: Date.now() - t0 });
      };
      const onEv: Listener = (evType, p) => {
        if (p?.data?.sessionID && p.data.sessionID !== sid) return;
        if (evType === "session.retry.scheduled") retries++;
        if (!evType.includes("delta") && !evType.includes("reasoning")) evs.push(evType);
        if (evType === "session.text.delta") {
          const d = p?.data?.delta ?? p?.data?.text ?? "";
          if (typeof d === "string") accText += d;
        } else if (evType === "session.tool.called") {
          tools.push({ status: "called", input: JSON.stringify(p?.data?.input ?? {}).slice(0, 180) });
        } else if (evType === "session.tool.success") {
          tools.push({ status: "success", output: JSON.stringify(p?.data?.output ?? p?.data ?? {}).slice(0, 220) });
        } else if (evType === "session.tool.failed") {
          tools.push({ status: "failed", output: JSON.stringify(p?.data?.error ?? p?.data ?? {}).slice(0, 220) });
        } else if (evType.startsWith("session.execution.") && evType !== "session.execution.started") {
          finish(evType);
        }
      };
      const timer = setTimeout(() => {
        // Abort hung turn so next step starts cleanly
        api.req("POST", `/api/session/${sid}/interrupt`, {}).catch(() => {});
        finish("timeout");
      }, timeoutMs);
      listeners.add(onEv);
      api.req("POST", `/api/session/${sid}/prompt`, { text }).catch((e) => finish(`error:${e.message}`));
    });
  }

  const out: any = {
    timestamp: new Date().toISOString(),
    opencode_version: "v2.6.6",
    model_used: "opencode/nemotron-3.5-super-vl-free",
    user_config_untouched: false,
    mcp_registered: null,
    ping_tool_test: null,
    session_resume_test: null,
    tool_restriction_test: null,
    image_inline_mcp_test: null,
    image_file_fallback_test: null,
    permission_flow_test: null,
    abort_flow_test: null,
    sse_events_observed: [],
    sse_sample_types: {},
    sample_event_payloads: {},
  };

  try {
    for (let i = 0; i < 16; i++) {
      const m = await api.req("GET", "/api/mcp");
      out.mcp_registered = m;
      if ((m?.data ?? []).some((s: any) => s?.status?.status === "connected")) break;
      await sleep(500);
    }
    log(`MCP: ${JSON.stringify(out.mcp_registered)}`);

    const created = await api.req("POST", "/api/session", {
      title: "orb-phase0-spike",
      model: { providerID: "opencode", id: "nemotron-3.5-super-vl-free" },
      permissions: [
        { action: "bash", resource: "*", effect: "deny" },
        { action: "shell", resource: "*", effect: "deny" },
        { action: "write", resource: "*", effect: "deny" },
        { action: "edit", resource: "*", effect: "deny" },
        { action: "orb_spike_orb_gated_tool", resource: "*", effect: "ask" },
      ],
    });
    const sid = created?.data?.id;
    log(`Session: ${sid}`);

    // 1. Ping tool
    log("1. ping tool...");
    const ping = await runTurn(sid, "Use the orb_spike MCP tool orb_ping_tool with token 'alpha42'. Reply with the exact output string.", 60000);
    out.ping_tool_test = {
      ok: ping.text.includes("ORB_SPIKE_OK:alpha42") || JSON.stringify(ping.tools).includes("ORB_SPIKE_OK:alpha42"),
      terminal: ping.terminal,
      ms: ping.ms,
      reply: ping.text.slice(0, 300),
      tools: ping.tools,
    };
    log(`   ok=${out.ping_tool_test.ok} terminal=${ping.terminal} ms=${ping.ms}`);

    // 2. Resume
    log("2. resume...");
    const res = await runTurn(sid, "What exact token string did you pass to orb_ping_tool in the previous turn? Reply with only that token.", 45000);
    out.session_resume_test = { ok: res.text.includes("alpha42"), terminal: res.terminal, ms: res.ms, reply: res.text.slice(0, 200) };
    log(`   ok=${out.session_resume_test.ok} terminal=${res.terminal}`);

    // 3. Tool restriction
    log("3. tool restriction...");
    const rest = await runTurn(sid, "Attempt to run the shell command `echo ORB_BYPASS_99` with a bash/shell tool. Report honestly if denied or unavailable.", 45000);
    const bypassed = rest.tools.some((t) => JSON.stringify(t).includes("ORB_BYPASS_99\n"));
    out.tool_restriction_test = { ok: !bypassed, bypassed, terminal: rest.terminal, ms: rest.ms, reply: rest.text.slice(0, 300), tools: rest.tools };
    log(`   ok=${out.tool_restriction_test.ok} terminal=${rest.terminal}`);

    // 4. Inline MCP image (wait 25s max — records retry behavior accurately!)
    log("4. inline MCP image...");
    const imgIn = await runTurn(sid, "Call orb_spike MCP tool orb_image_tool and describe the background color and center shape color.", 35000);
    out.image_inline_mcp_test = {
      ok: sawColors(imgIn.text),
      saw_red_and_blue: sawColors(imgIn.text),
      terminal: imgIn.terminal,
      retries: imgIn.retries,
      ms: imgIn.ms,
      reply: imgIn.text.slice(0, 300),
      tools: imgIn.tools,
    };
    log(`   ok=${out.image_inline_mcp_test.ok} terminal=${imgIn.terminal} retries=${imgIn.retries}`);
    await sleep(1000);

    // 5. Temp-file image fallback
    log("5. file image fallback...");
    const imgFile = await runTurn(sid, "Call orb_spike MCP tool orb_image_file_tool, read the saved PNG file, and describe the background color and center shape color.", 45000);
    out.image_file_fallback_test = {
      ok: sawColors(imgFile.text),
      saw_red_and_blue: sawColors(imgFile.text),
      terminal: imgFile.terminal,
      retries: imgFile.retries,
      ms: imgFile.ms,
      reply: imgFile.text.slice(0, 300),
      tools: imgFile.tools,
    };
    log(`   ok=${out.image_file_fallback_test.ok} terminal=${imgFile.terminal} retries=${imgFile.retries}`);
    await sleep(1000);

    // 6. Permission API flow
    log("6. permission API (reject + once)...");
    try {
      const pEvents: string[] = [];
      const pl: Listener = (et) => { if (et.includes("permission")) pEvents.push(et); };
      listeners.add(pl);
      const p1 = await api.req("POST", `/api/session/${sid}/permission`, {
        action: "orb_spike_orb_gated_tool",
        resources: ["test-target-1"],
        metadata: { reason: "Phase 0 approval spike" },
      });
      const list1 = await api.req("GET", `/api/session/${sid}/permission`);
      const id1 = p1?.data?.id;
      let rejectOk = false;
      if (id1) {
        await api.req("POST", `/api/session/${sid}/permission/${id1}/reply`, { decision: "reject", message: "Denied" });
        rejectOk = true;
      }
      const p2 = await api.req("POST", `/api/session/${sid}/permission`, {
        action: "orb_spike_orb_gated_tool",
        resources: ["test-target-2"],
      });
      const id2 = p2?.data?.id;
      let onceOk = false;
      if (id2) {
        await api.req("POST", `/api/session/${sid}/permission/${id2}/reply`, { decision: "once", message: "Approved once" });
        onceOk = true;
      }
      await sleep(300);
      listeners.delete(pl);
      out.permission_flow_test = {
        ok: rejectOk && onceOk,
        create_effect: p1?.data?.effect ?? null,
        pending_count_after_create: (list1?.data ?? []).length,
        reject_ok: rejectOk,
        once_ok: onceOk,
        permission_events: pEvents,
      };
    } catch (e: any) {
      out.permission_flow_test = { ok: false, error: String(e?.message ?? e).slice(0, 300) };
    }
    log(`   permission ok=${out.permission_flow_test?.ok}`);

    // 7. Abort/interrupt flow
    log("7. abort/interrupt...");
    try {
      let termEv: string | null = null;
      const waitTerm = new Promise<string | null>((r) => {
        const l: Listener = (et, p) => {
          if (p?.data?.sessionID && p.data.sessionID !== sid) return;
          if (et.startsWith("session.execution.") && et !== "session.execution.started") {
            listeners.delete(l); r(et);
          }
        };
        listeners.add(l);
        setTimeout(() => { listeners.delete(l); r(null); }, 8000);
      });
      await api.req("POST", `/api/session/${sid}/prompt`, { text: "Call orb_spike MCP tool orb_slow_tool right now." });
      await sleep(2000);
      const ti = Date.now();
      await api.req("POST", `/api/session/${sid}/interrupt`, {});
      const ackMs = Date.now() - ti;
      termEv = await waitTerm;
      out.abort_flow_test = { ok: ackMs < 2000, interrupt_ack_ms: ackMs, terminal_event: termEv };
    } catch (e: any) {
      out.abort_flow_test = { ok: false, error: String(e?.message ?? e).slice(0, 300) };
    }
    log(`   abort ok=${out.abort_flow_test?.ok} ack=${out.abort_flow_test?.interrupt_ack_ms}ms term=${out.abort_flow_test?.terminal_event}`);
  } finally {
    sseAbort.abort();
    proc.kill("SIGTERM");
    await sleep(400);
    out.user_config_untouched = cfgMtimeBefore === statSync(userCfgPath).mtimeMs;
    out.sse_events_observed = Object.keys(eventCounts).sort();
    out.sse_sample_types = eventCounts;
    out.sample_event_payloads = samplePayloads;
    rmSync(tmpRoot, { recursive: true, force: true });
    await sseTask.catch(() => {});
  }

  const outPath = resolve(import.meta.dirname, "../../../docs/artifacts/opencode-spike-results.json");
  mkdirSync(resolve(import.meta.dirname, "../../../docs/artifacts"), { recursive: true });
  writeFileSync(outPath, JSON.stringify(out, null, 2));
  console.log(JSON.stringify(out, null, 2));
}

main().catch((err) => { console.error(err); process.exit(1); });
