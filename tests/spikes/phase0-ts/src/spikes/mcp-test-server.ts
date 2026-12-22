import { deflateSync } from "node:zlib";
import { writeFileSync, mkdtempSync } from "node:fs";
import { join } from "node:path";
import { tmpdir } from "node:os";
import readline from "node:readline";

// Minimal PNG encoder for a crisp 160x160 test image:
// Solid bright BLUE background with a solid bright RED square in the center.
// No text hint is returned in the MCP text block, so only a VL model that
// actually receives the image can correctly identify the colors and shape.
function crc32(buf: Buffer): number {
  let c = 0xffffffff;
  for (let i = 0; i < buf.length; i++) {
    c ^= buf[i];
    for (let k = 0; k < 8; k++) {
      c = c & 1 ? 0xedb88320 ^ (c >>> 1) : c >>> 1;
    }
  }
  return (c ^ 0xffffffff) >>> 0;
}

function pngChunk(type: string, data: Buffer): Buffer {
  const len = Buffer.alloc(4);
  len.writeUInt32BE(data.length, 0);
  const typeBuf = Buffer.from(type, "ascii");
  const crcBuf = Buffer.alloc(4);
  crcBuf.writeUInt32BE(crc32(Buffer.concat([typeBuf, data])), 0);
  return Buffer.concat([len, typeBuf, data, crcBuf]);
}

function makeRedSquareOnBluePng(size = 160): Buffer {
  const raw = Buffer.alloc(size * (1 + size * 3));
  const margin = Math.floor(size * 0.25);
  for (let y = 0; y < size; y++) {
    const rowStart = y * (1 + size * 3);
    raw[rowStart] = 0; // filter type None
    for (let x = 0; x < size; x++) {
      const px = rowStart + 1 + x * 3;
      const inSquare =
        x >= margin && x < size - margin && y >= margin && y < size - margin;
      if (inSquare) {
        // Pure red
        raw[px] = 240;
        raw[px + 1] = 20;
        raw[px + 2] = 20;
      } else {
        // Pure blue
        raw[px] = 20;
        raw[px + 1] = 60;
        raw[px + 2] = 240;
      }
    }
  }
  const ihdr = Buffer.alloc(13);
  ihdr.writeUInt32BE(size, 0);
  ihdr.writeUInt32BE(size, 4);
  ihdr[8] = 8; // bit depth
  ihdr[9] = 2; // RGB
  ihdr[10] = 0;
  ihdr[11] = 0;
  ihdr[12] = 0;
  const sig = Buffer.from([137, 80, 78, 71, 13, 10, 26, 10]);
  return Buffer.concat([
    sig,
    pngChunk("IHDR", ihdr),
    pngChunk("IDAT", deflateSync(raw)),
    pngChunk("IEND", Buffer.alloc(0)),
  ]);
}

const PNG_BYTES = makeRedSquareOnBluePng(160);
const PNG_BASE64 = PNG_BYTES.toString("base64");

let activeSleepTimer: ReturnType<typeof setTimeout> | null = null;
const inFlightSlow = new Map<string | number, () => void>();

function send(msg: Record<string, unknown>): void {
  process.stdout.write(JSON.stringify(msg) + "\n");
}

const TOOLS = [
  {
    name: "orb_ping_tool",
    description: "Returns a deterministic spike acknowledgement string.",
    inputSchema: {
      type: "object",
      properties: {
        token: { type: "string", description: "Arbitrary token to echo back." },
      },
      required: ["token"],
    },
  },
  {
    name: "orb_image_tool",
    description: "Returns a PNG image inline as an MCP image content block.",
    inputSchema: {
      type: "object",
      properties: {},
    },
  },
  {
    name: "orb_image_file_tool",
    description: "Writes the test PNG to a private mode-0600 temporary file and returns its path.",
    inputSchema: {
      type: "object",
      properties: {},
    },
  },
  {
    name: "orb_gated_tool",
    description: "A test tool gated by permission policy (ask).",
    inputSchema: {
      type: "object",
      properties: {
        label: { type: "string" },
      },
    },
  },
  {
    name: "orb_slow_tool",
    description: "Sleeps for 15 seconds unless cancelled, used to verify interrupt/abort behavior.",
    inputSchema: {
      type: "object",
      properties: {},
    },
  },
];

const rl = readline.createInterface({ input: process.stdin, crlfDelay: Infinity });
rl.on("line", (line) => {
  if (!line.trim()) return;
  let req: {
    jsonrpc?: string;
    id?: string | number;
    method?: string;
    params?: Record<string, unknown>;
  };
  try {
    req = JSON.parse(line);
  } catch {
    return;
  }

  const { id, method, params } = req;

  if (method === "notifications/cancelled") {
    const reqId = (params?.requestId ?? "") as string | number;
    const cancel = inFlightSlow.get(reqId);
    if (cancel) {
      cancel();
      inFlightSlow.delete(reqId);
    }
    return;
  }

  if (method === "notifications/initialized") {
    return;
  }

  if (method === "initialize") {
    send({
      jsonrpc: "2.0",
      id,
      result: {
        protocolVersion: "2024-11-05",
        capabilities: { tools: {} },
        serverInfo: { name: "orb-spike-mcp", version: "0.1.0" },
      },
    });
    return;
  }

  if (method === "ping") {
    send({ jsonrpc: "2.0", id, result: {} });
    return;
  }

  if (method === "tools/list") {
    send({ jsonrpc: "2.0", id, result: { tools: TOOLS } });
    return;
  }

  if (method === "tools/call") {
    const name = String(params?.name ?? "");
    const args = (params?.arguments ?? {}) as Record<string, unknown>;

    if (name === "orb_ping_tool") {
      const token = String(args.token ?? "none");
      send({
        jsonrpc: "2.0",
        id,
        result: {
          content: [{ type: "text", text: `ORB_SPIKE_OK:${token}` }],
        },
      });
      return;
    }

    if (name === "orb_image_tool") {
      send({
        jsonrpc: "2.0",
        id,
        result: {
          content: [
            { type: "text", text: "Image attached. Describe what shape and colors you see." },
            { type: "image", data: PNG_BASE64, mimeType: "image/png" },
          ],
        },
      });
      return;
    }

    if (name === "orb_image_file_tool") {
      const dir = mkdtempSync(join(tmpdir(), "orb-img-spike-"));
      const filePath = join(dir, "sample.png");
      writeFileSync(filePath, PNG_BYTES, { mode: 0o600 });
      send({
        jsonrpc: "2.0",
        id,
        result: {
          content: [
            {
              type: "text",
              text: `Saved image to ${filePath}. Inspect that image file and describe the shape and colors you see.`,
            },
          ],
        },
      });
      return;
    }

    if (name === "orb_gated_tool") {
      send({
        jsonrpc: "2.0",
        id,
        result: {
          content: [{ type: "text", text: `GATED_EXECUTED:${String(args.label ?? "ok")}` }],
        },
      });
      return;
    }

    if (name === "orb_slow_tool") {
      let done = false;
      const finish = (text: string) => {
        if (done) return;
        done = true;
        if (activeSleepTimer) {
          clearTimeout(activeSleepTimer);
          activeSleepTimer = null;
        }
        inFlightSlow.delete(id ?? "");
        send({
          jsonrpc: "2.0",
          id,
          result: { content: [{ type: "text", text }] },
        });
      };
      inFlightSlow.set(id ?? "", () => finish("SLOW_TOOL_CANCELLED"));
      activeSleepTimer = setTimeout(() => finish("SLOW_TOOL_FINISHED"), 15000);
      return;
    }

    send({
      jsonrpc: "2.0",
      id,
      error: { code: -32601, message: `Unknown tool: ${name}` },
    });
    return;
  }

  if (id !== undefined) {
    send({
      jsonrpc: "2.0",
      id,
      error: { code: -32601, message: `Method not found: ${method}` },
    });
  }
});
