import { spawn, type ChildProcess } from "node:child_process";
import { mkdtempSync, writeFileSync, rmSync, mkdirSync } from "node:fs";
import { tmpdir } from "node:os";
import { join, resolve } from "node:path";
import net from "node:net";

// Focused VL image-handoff comparison on OpenCode v2.6.6:
// Does OpenCode forward MCP `type: "image"` blocks directly to the VL model,
// or is the private 0600 temp-file fallback needed?

function getFreePort(): Promise<number> {
  return new Promise((res, rej) => {
    const s = net.createServer();
    s.listen(0, "127.0.0.1", () => {
      const a = s.address();
      if (!a || typeof a === "string") return rej(new Error("no port"));
      const p = a.port; s.close(() => res(p));
    });
  });
}
const sleep = (ms: number) => new Promise((r) => setTimeout(r, ms));
const sawColors = (t: string) => t.toLowerCase().includes("red") && t.toLowerCase().includes("blue");

async function main() {
  const tmpRoot = mkdtempSync(join(tmpdir(), "orb-oc-img-"));
  const workDir = join(tmpRoot, "work"); const cfgDir = join(tmpRoot, "cfg");
  mkdirSync(workDir, { recursive: true }); mkdirSync(cfgDir, { recursive: true });
  const mcpScript = resolve(import.meta.dirname, "mcp-test-server.ts");
  const cfg = {
    $schema: "https://opencode.ai/config.json",
    mcp: { orb_spike: { type: "local", command: ["bun", "run", mcpScript], enabled: true } },
    permission: { bash: "deny", shell: "deny", write: "deny", edit: "deny" },
  };
  writeFileSync(join(cfgDir, "opencode.json"), JSON.stringify(cfg, null, 2));
  writeFileSync(join(workDir, "opencode.json"), JSON.stringify(cfg, null, 2));

  const port = await getFreePort();
  const baseUrl = `http://127.0.0.1:${port}`;
  const proc: ChildProcess = spawn("opencode", ["serve", "--hostname", "127.0.0.1", "--port", String(port)], {
    cwd: workDir, env: { ...process.env, OPENCODE_CONFIG_DIR: cfgDir }, stdio: ["ignore", "pipe", "pipe"],
  });
  const password = await new Promise<string>((res, rej) => {
    let out = "";
    const t = setTimeout(() => rej(new Error("startup timeout")), 15000);
    const fn = (c: Buffer) => { out += c.toString(); const m = out.match(/server password (\S+)/); if (m) { clearTimeout(t); res(m[1]); } };
    proc.stdout?.on("data", fn); proc.stderr?.on("data", fn);
  });
  const auth = "Basic " + Buffer.from(`opencode:${password}`).toString("base64");
  const req = async (m: string, p: string, b?: any) => {
    const r = await fetch(`${baseUrl}${p}`, {
      method: m, headers: { Authorization: auth, ...(b ? { "Content-Type": "application/json" } : {}) },
      body: b ? JSON.stringify(b) : undefined,
    });
    const txt = await r.text();
    if (!r.ok) throw new Error(`${m} ${p} -> ${r.status}: ${txt.slice(0, 200)}`);
    return txt ? JSON.parse(txt) : null;
  };

  const listeners = new Set<(et: string, p: any) => void>();
  const abort = new AbortController();
  const sse = (async () => {
    try {
      const r = await fetch(`${baseUrl}/api/event`, { headers: { Authorization: auth, Accept: "text/event-stream" }, signal: abort.signal });
      const dec = new TextDecoder(); let buf = "";
      for await (const ch of r.body as any) {
        buf += dec.decode(ch, { stream: true });
        let i;
        while ((i = buf.indexOf("\n\n")) !== -1) {
          const blk = buf.slice(0, i); buf = buf.slice(i + 2);
          const dl = blk.split("\n").find((l) => l.startsWith("data:"));
          if (!dl) continue;
          try { const p = JSON.parse(dl.slice(5).trim()); for (const l of listeners) l(String(p?.type ?? ""), p); } catch {}
        }
      }
    } catch {}
  })();

  const runTurn = (sid: string, text: string, ms = 45000) => new Promise<{ terminal: string; text: string; ms: number; toolPreview: string }>((res) => {
    const t0 = Date.now(); let acc = ""; let tp = ""; let done = false;
    const fin = (term: string) => { if (done) return; done = true; clearTimeout(to); listeners.delete(l); res({ terminal: term, text: acc.trim(), ms: Date.now() - t0, toolPreview: tp }); };
    const l = (et: string, p: any) => {
      if (p?.data?.sessionID && p.data.sessionID !== sid) return;
      if (et === "session.text.delta" && typeof p?.data?.delta === "string") acc += p.data.delta;
      if (et === "session.tool.success") tp = JSON.stringify(p?.data?.content ?? p?.data ?? "").slice(0, 260);
      if (et.startsWith("session.execution.") && et !== "session.execution.started") fin(et);
    };
    const to = setTimeout(() => { req("POST", `/api/session/${sid}/interrupt`, {}).catch(() => {}); fin("timeout"); }, ms);
    listeners.add(l);
    req("POST", `/api/session/${sid}/prompt`, { text }).catch((e) => fin(`err:${e.message}`));
  });

  const out: any = { timestamp: new Date().toISOString(), models: [] };
  try {
    for (let i = 0; i < 16; i++) {
      const m = await req("GET", "/api/mcp");
      if ((m?.data ?? []).some((s: any) => s?.status?.status === "connected")) break;
      await sleep(500);
    }
    for (const model of [
      { providerID: "claude-agent", id: "claude-haiku-4-5-20251001" },
      { providerID: "openai", id: "gpt-5.6-luna-fast" },
    ]) {
      const label = `${model.providerID}/${model.id}`;
      const s = await req("POST", "/api/session", { title: `img-${model.id}`, model });
      const sid = s?.data?.id;
      const tInline = await runTurn(sid, "Call orb_spike.orb_image_tool (via tools.orb_spike.orb_image_tool({})). Tell me the exact background color and center shape/color you see in the image. Do not guess.", 45000);
      const tFile = await runTurn(sid, "Call orb_spike.orb_image_file_tool (via tools.orb_spike.orb_image_file_tool({})), then read/view the returned PNG file path, and tell me the exact background color and center shape/color.", 45000);
      const entry = {
        model: label,
        inline_mcp_image: { saw_red_and_blue: sawColors(tInline.text), ...tInline },
        file_fallback_image: { saw_red_and_blue: sawColors(tFile.text), ...tFile },
      };
      out.models.push(entry);
      if (entry.inline_mcp_image.saw_red_and_blue || entry.file_fallback_image.saw_red_and_blue) break;
    }
  } finally {
    abort.abort(); proc.kill("SIGTERM"); await sleep(300); rmSync(tmpRoot, { recursive: true, force: true }); await sse.catch(() => {});
  }
  const outPath = resolve(import.meta.dirname, "../../../docs/artifacts/opencode-image-handoff-results.json");
  writeFileSync(outPath, JSON.stringify(out, null, 2));
  console.log(JSON.stringify(out, null, 2));
}
main().catch((e) => { console.error(e); process.exit(1); });
