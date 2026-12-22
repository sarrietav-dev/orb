//! Mediated Desktop MCP Server (`orbctl mcp-desktop`).
//!
//! Exposes Orb's typed desktop tools over stdio JSON-RPC 2.0 MCP.
//! Every mutating tool call MUST pass `internal.gate_action` on `orb-host`
//! (checking lock state, `(task_id, lease_generation)`, and risk/approval policy)
//! before executing against Hyprland 0.57.2 / wtype / grim (with Hypruse safety invariants).

use anyhow::{Context, Result};
use orb_protocol::{read_bounded_line, write_json_line, PROTOCOL_VERSION};
use orb_tools::{
    detect_instance_signature, inject_text, is_session_locked, list_outputs, list_windows,
    parse_key_chord, query_active_window, query_json, resolve_hypr_env, resolve_window_selector,
    send_key_chord, FocusObserver,
};
use serde_json::{json, Value};
use std::path::PathBuf;
use std::process::{Command, Stdio};
use tokio::io::BufReader;
use tokio::net::UnixStream;

const READ_ONLY_TOOLS: &[&str] = &[
    "desktop_state",
    "screenshot",
    "accessible_ui",
    "focused_editable",
    "verify_state",
    "report_progress",
];

fn tool_definitions() -> Value {
    json!([
        {
            "name": "desktop_state",
            "description": "Inspect Hyprland monitors, active workspace, active window, focus metadata, and all open windows (address, class, title, workspace_id).",
            "inputSchema": { "type": "object", "properties": {} }
        },
        {
            "name": "screenshot",
            "description": "Capture metadata summary of the active output (safe non-secret check).",
            "inputSchema": { "type": "object", "properties": { "output": { "type": "string" } } }
        },
        {
            "name": "accessible_ui",
            "description": "Inspect best-effort focus/editability metadata for the active window.",
            "inputSchema": { "type": "object", "properties": {} }
        },
        {
            "name": "focused_editable",
            "description": "Report whether the focused element is editable, noneditable, or unknown (never returns passwords).",
            "inputSchema": { "type": "object", "properties": {} }
        },
        {
            "name": "open_app",
            "description": "Open an allowlisted desktop app by name (brave, chromium, firefox, foot, kitty, alacritty, ghostty, nautilus, code, etc. — no raw shell).",
            "inputSchema": { "type": "object", "properties": { "app": { "type": "string" } }, "required": ["app"] }
        },
        {
            "name": "open_url",
            "description": "Open an http(s):// URL in a new tab in the default browser via omarchy-launch-browser. To navigate inside an already-open tab instead of opening a new tab, use focus_window + key_chord('Ctrl+L') + type_text + key_chord('Return').",
            "inputSchema": { "type": "object", "properties": { "url": { "type": "string" } }, "required": ["url"] }
        },
        {
            "name": "focus_window",
            "description": "Focus a Hyprland window by address:0x..., class:..., or app/title substring (e.g. 'brave' or 'brave-browser').",
            "inputSchema": { "type": "object", "properties": { "window": { "type": "string" } }, "required": ["window"] }
        },
        {
            "name": "switch_workspace",
            "description": "Switch Hyprland workspace by number/name.",
            "inputSchema": { "type": "object", "properties": { "workspace": { "type": "string" } }, "required": ["workspace"] }
        },
        {
            "name": "click",
            "description": "Unavailable without a Wayland virtual pointer; returns an error if called.",
            "inputSchema": { "type": "object", "properties": { "x": { "type": "number" }, "y": { "type": "number" }, "button": { "type": "string" } }, "required": ["x", "y"] }
        },
        {
            "name": "double_click",
            "description": "Unavailable without a Wayland virtual pointer; returns an error if called.",
            "inputSchema": { "type": "object", "properties": { "x": { "type": "number" }, "y": { "type": "number" } }, "required": ["x", "y"] }
        },
        {
            "name": "scroll",
            "description": "Unavailable without a Wayland virtual pointer; returns an error if called.",
            "inputSchema": { "type": "object", "properties": { "delta": { "type": "number" } }, "required": ["delta"] }
        },
        {
            "name": "drag",
            "description": "Unavailable without a Wayland virtual pointer; returns an error if called.",
            "inputSchema": { "type": "object", "properties": { "x1": { "type": "number" }, "y1": { "type": "number" }, "x2": { "type": "number" }, "y2": { "type": "number" } }, "required": ["x1","y1","x2","y2"] }
        },
        {
            "name": "type_text",
            "description": "Type UTF-8 text into the currently focused Wayland window.",
            "inputSchema": { "type": "object", "properties": { "text": { "type": "string" }, "risk": { "type": "string" } }, "required": ["text"] }
        },
        {
            "name": "key_chord",
            "description": "Send a keyboard chord via wtype (e.g. Ctrl+L, Ctrl+T, Return, Super+Q). Destructive chords trigger user approval.",
            "inputSchema": { "type": "object", "properties": { "chord": { "type": "string" }, "summary": { "type": "string" }, "target": { "type": "string" }, "effect": { "type": "string" }, "risk": { "type": "string" } }, "required": ["chord"] }
        },
        {
            "name": "verify_state",
            "description": "Re-read active Hyprland window/workspace state and all open windows to confirm an action.",
            "inputSchema": { "type": "object", "properties": {} }
        },
        {
            "name": "report_progress",
            "description": "Emit a concise 1-line factual progress update to the user's Orb pill.",
            "inputSchema": { "type": "object", "properties": { "summary": { "type": "string" } }, "required": ["summary"] }
        }
    ])
}

async fn gate_action(
    sock_path: &PathBuf,
    task_id: &str,
    lease_gen: u64,
    tool: &str,
    args: &Value,
) -> Result<Value> {
    let stream = UnixStream::connect(sock_path)
        .await
        .with_context(|| format!("connect to orb-host {}", sock_path.display()))?;
    let (rd, mut wr) = stream.into_split();
    let mut reader = BufReader::new(rd);

    let summary = args
        .get("summary")
        .and_then(Value::as_str)
        .map(str::to_string)
        .unwrap_or_else(|| format!("Run {tool}"));
    let target = args
        .get("target")
        .and_then(Value::as_str)
        .map(str::to_string)
        .unwrap_or_else(|| {
            query_active_window()
                .map(|w| w.class)
                .unwrap_or_else(|| "desktop".into())
        });
    let effect = args
        .get("effect")
        .and_then(Value::as_str)
        .map(str::to_string)
        .unwrap_or_else(|| format!("Executes {tool} on Omarchy desktop"));
    let risk_hint = args.get("risk").and_then(Value::as_str);

    let req = json!({
        "v": PROTOCOL_VERSION,
        "id": "gate-1",
        "method": "internal.gate_action",
        "params": {
            "task_id": task_id,
            "lease_generation": lease_gen,
            "tool": tool,
            "args": args,
            "summary": summary,
            "target": target,
            "effect": effect,
            "risk_hint": risk_hint,
        }
    });
    write_json_line(&mut wr, &req).await?;
    loop {
        let line = read_bounded_line(&mut reader).await?;
        let v: Value = serde_json::from_str(&line)?;
        if v.get("id").and_then(Value::as_str) == Some("gate-1") {
            return Ok(v);
        }
    }
}

fn lua_escape(s: &str) -> String {
    s.replace('\\', "\\\\").replace('"', "\\\"").replace('\n', "").replace('\0', "")
}

fn dispatch_lua(expr: &str) -> Result<String> {
    let sig = detect_instance_signature().context("Hyprland instance not found")?;
    let out = Command::new("hyprctl")
        .args(["-i", &sig, "dispatch", expr])
        .env("HYPRUSE_BACKGROUND", "0")
        .env("HYPRUSE_CLIPBOARD", "0")
        .env("HYPRUSE_AUTH_GUARD", "1")
        .output()
        .context("run hyprctl dispatch")?;
    if !out.status.success() {
        anyhow::bail!("hyprctl failed: {}", String::from_utf8_lossy(&out.stderr).trim());
    }
    let stdout = String::from_utf8_lossy(&out.stdout).trim().to_string();
    if !stdout.is_empty() && !stdout.eq_ignore_ascii_case("ok") {
        anyhow::bail!("hyprctl dispatch returned error: {stdout}");
    }
    Ok(stdout)
}

fn execute_tool(name: &str, args: &Value) -> Result<Value> {
    match name {
        "desktop_state" | "verify_state" => {
            let outputs = list_outputs();
            let ws = query_json("activeworkspace").unwrap_or(Value::Null);
            let win = query_active_window();
            let windows = list_windows();
            Ok(json!({
                "locked": is_session_locked(),
                "outputs": outputs,
                "active_workspace": ws,
                "active_window": win,
                "windows": windows,
            }))
        }
        "accessible_ui" | "focused_editable" => {
            let mut obs = FocusObserver::new();
            let _ = obs.poll();
            Ok(serde_json::to_value(obs.current())?)
        }
        "screenshot" => {
            let env = resolve_hypr_env();
            let out_name = args.get("output").and_then(Value::as_str).unwrap_or("HDMI-A-1");
            let out = Command::new("grim")
                .args(["-o", out_name, "-"])
                .env("XDG_RUNTIME_DIR", &env.xdg_runtime_dir)
                .env("WAYLAND_DISPLAY", &env.wayland_display)
                .stdin(Stdio::null())
                .output();
            match out {
                Ok(o) if o.status.success() => Ok(json!({
                    "ok": true,
                    "output": out_name,
                    "bytes": o.stdout.len(),
                })),
                Ok(o) => anyhow::bail!("grim failed: {}", String::from_utf8_lossy(&o.stderr).trim()),
                Err(e) => anyhow::bail!("grim unavailable: {e}"),
            }
        }
        "report_progress" => {
            Ok(json!({ "ok": true, "summary": args.get("summary").and_then(Value::as_str).unwrap_or("") }))
        }
        "switch_workspace" => {
            let ws = args.get("workspace").and_then(Value::as_str).unwrap_or("9");
            let safe_ws: String = ws.chars().filter(|c| c.is_ascii_alphanumeric() || *c == '-' || *c == '_').collect();
            anyhow::ensure!(!safe_ws.is_empty(), "invalid workspace");
            dispatch_lua(&format!("hl.dsp.focus({{ workspace = \"{}\" }})", lua_escape(&safe_ws)))?;
            Ok(json!({ "ok": true, "workspace": safe_ws }))
        }
        "focus_window" => {
            let w = args.get("window").and_then(Value::as_str).unwrap_or("");
            anyhow::ensure!(!w.is_empty(), "missing window selector");
            let windows = list_windows();
            let active_ws_id = query_json("activeworkspace")
                .and_then(|v| v.get("id").and_then(Value::as_i64));
            let resolved = resolve_window_selector(w, &windows, active_ws_id).ok_or_else(|| {
                let available: Vec<String> = windows
                    .iter()
                    .map(|win| format!("{} (ws {}, {})", win.class, win.workspace_id, win.address))
                    .collect();
                anyhow::anyhow!("window '{w}' not found. Open windows: {}", available.join(", "))
            })?;
            dispatch_lua(&format!("hl.dsp.focus({{ window = \"{}\" }})", lua_escape(&resolved)))?;
            Ok(json!({ "ok": true, "window": w, "resolved": resolved }))
        }
        "open_app" => {
            let app = args.get("app").and_then(Value::as_str).unwrap_or("");
            const ALLOWED_APPS: &[&str] = &[
                "foot", "kitty", "alacritty", "ghostty",
                "brave", "brave-browser", "chromium", "firefox", "zen-browser", "google-chrome-stable",
                "nautilus", "gnome-calculator", "qalculate-gtk", "code", "obsidian",
                "spotify", "spotifast", "omarchy-launch-browser",
            ];
            let app_l = app.to_ascii_lowercase();
            anyhow::ensure!(
                ALLOWED_APPS.contains(&app_l.as_str()),
                "app '{app}' is not in Orb's safe allowlist"
            );
            let bin = match app_l.as_str() {
                "brave-browser" => "brave",
                other => other,
            };
            dispatch_lua(&format!("hl.dsp.exec_cmd(\"{}\")", lua_escape(bin)))?;
            Ok(json!({ "ok": true, "app": bin }))
        }
        "open_url" => {
            let url = args.get("url").and_then(Value::as_str).unwrap_or("").trim();
            anyhow::ensure!(
                (url.starts_with("http://") || url.starts_with("https://"))
                    && !url.chars().any(|c| c.is_whitespace() || c.is_control()),
                "invalid URL: must start with http:// or https:// with no whitespace"
            );
            let env = resolve_hypr_env();
            let mut cmd = Command::new("omarchy-launch-browser");
            cmd.arg(url)
                .env("XDG_RUNTIME_DIR", &env.xdg_runtime_dir)
                .env("WAYLAND_DISPLAY", &env.wayland_display)
                .env("DBUS_SESSION_BUS_ADDRESS", &env.dbus_session_bus_address)
                .stdin(Stdio::null());
            if let Some(sig) = &env.instance_signature {
                cmd.env("HYPRLAND_INSTANCE_SIGNATURE", sig);
            }
            let out = cmd.output().context("run omarchy-launch-browser")?;
            if !out.status.success() {
                anyhow::bail!(
                    "omarchy-launch-browser failed: {}",
                    String::from_utf8_lossy(&out.stderr).trim()
                );
            }
            Ok(json!({ "ok": true, "url": url }))
        }
        "click" | "double_click" | "scroll" | "drag" => {
            anyhow::bail!(
                "{name} is not available without a Wayland virtual pointer; use focus_window, switch_workspace, key_chord, type_text, open_app, or open_url instead"
            );
        }
        "type_text" => {
            let text = args.get("text").and_then(Value::as_str).unwrap_or("");
            let mut obs = FocusObserver::new();
            let _ = obs.poll();
            inject_text(text, None, obs.current(), is_session_locked())?;
            Ok(json!({ "ok": true, "typed_bytes": text.len() }))
        }
        "key_chord" => {
            let chord = args.get("chord").and_then(Value::as_str).unwrap_or("");
            let (mods, key) = parse_key_chord(chord)?;
            if mods == ["logo"] && (key == "q" || key == "w") {
                dispatch_lua("hl.dsp.window.close()")?;
                Ok(json!({ "ok": true, "chord": chord, "dispatched": true, "via": "hyprland" }))
            } else {
                send_key_chord(chord, is_session_locked())?;
                Ok(json!({ "ok": true, "chord": chord, "dispatched": true, "via": "wtype" }))
            }
        }
        other => anyhow::bail!("unknown tool: {other}"),
    }
}

pub async fn run_mcp_desktop(sock_path: PathBuf, task_id: String, lease_gen: u64) -> Result<()> {
    let mut stdin = BufReader::new(tokio::io::stdin());
    let mut stdout = tokio::io::stdout();

    loop {
        let line = match read_bounded_line(&mut stdin).await {
            Ok(l) => l,
            Err(_) => break,
        };
        if line.trim().is_empty() {
            continue;
        }
        let req: Value = match serde_json::from_str(&line) {
            Ok(v) => v,
            Err(_) => continue,
        };
        let id = req.get("id").cloned().unwrap_or(Value::Null);
        let method = req.get("method").and_then(Value::as_str).unwrap_or("");
        let params = req.get("params").cloned().unwrap_or_else(|| json!({}));

        // Notifications have no id and expect no response.
        if id.is_null() && method.starts_with("notifications/") {
            continue;
        }

        let response = match method {
            "initialize" => {
                tracing::debug!(task_id = %task_id, lease_gen, "mcp initialize");
                json!({
                    "jsonrpc": "2.0",
                    "id": id,
                    "result": {
                        "protocolVersion": "2024-11-05",
                        "capabilities": { "tools": {} },
                        "serverInfo": { "name": "orb-desktop-mcp", "version": env!("CARGO_PKG_VERSION") }
                    }
                })
            }
            "tools/list" => {
                tracing::debug!(task_id = %task_id, "mcp tools/list");
                json!({
                    "jsonrpc": "2.0",
                    "id": id,
                    "result": { "tools": tool_definitions() }
                })
            }
            "tools/call" => {
                let tool_name = params.get("name").and_then(Value::as_str).unwrap_or("");
                let tool_args = params.get("arguments").cloned().unwrap_or_else(|| json!({}));

                // Gate EVERY mutating action through orb-host lease + approval policy!
                let is_readonly = READ_ONLY_TOOLS.contains(&tool_name);
                tracing::info!(task_id = %task_id, lease_gen, tool = %tool_name, is_readonly, "mcp tools/call");
                if !is_readonly {
                    match gate_action(&sock_path, &task_id, lease_gen, tool_name, &tool_args).await {
                        Ok(gate_rsp) => {
                            if let Some(err) = gate_rsp.get("error").filter(|e| !e.is_null()) {
                                let msg = err.get("message").and_then(Value::as_str).unwrap_or("denied by host gate");
                                tracing::warn!(task_id = %task_id, tool = %tool_name, reason = %msg, "mcp gate error");
                                let err_out = json!({
                                    "jsonrpc": "2.0",
                                    "id": id,
                                    "result": {
                                        "isError": true,
                                        "content": [{ "type": "text", "text": format!("Denied by Orb host gate: {msg}") }]
                                    }
                                });
                                write_json_line(&mut stdout, &err_out).await?;
                                continue;
                            }
                            let allowed = gate_rsp
                                .get("result")
                                .and_then(|r| r.get("allowed"))
                                .and_then(Value::as_bool)
                                .unwrap_or(false);
                            if !allowed {
                                let reason = gate_rsp
                                    .get("result")
                                    .and_then(|r| r.get("reason"))
                                    .and_then(Value::as_str)
                                    .unwrap_or("denied");
                                let err_out = json!({
                                    "jsonrpc": "2.0",
                                    "id": id,
                                    "result": {
                                        "isError": true,
                                        "content": [{ "type": "text", "text": format!("Action blocked: {reason}") }]
                                    }
                                });
                                write_json_line(&mut stdout, &err_out).await?;
                                continue;
                            }
                        }
                        Err(e) => {
                            let err_out = json!({
                                "jsonrpc": "2.0",
                                "id": id,
                                "result": {
                                    "isError": true,
                                    "content": [{ "type": "text", "text": format!("Host gate unreachable: {e}") }]
                                }
                            });
                            write_json_line(&mut stdout, &err_out).await?;
                            continue;
                        }
                    }
                }

                match execute_tool(tool_name, &tool_args) {
                    Ok(val) => {
                        tracing::debug!(task_id = %task_id, tool = %tool_name, "mcp tool ok");
                        json!({
                            "jsonrpc": "2.0",
                            "id": id,
                            "result": {
                                "content": [{ "type": "text", "text": serde_json::to_string(&val)? }]
                            }
                        })
                    }
                    Err(e) => {
                        tracing::warn!(task_id = %task_id, tool = %tool_name, error = %e, "mcp tool failed");
                        json!({
                            "jsonrpc": "2.0",
                            "id": id,
                            "result": {
                                "isError": true,
                                "content": [{ "type": "text", "text": e.to_string() }]
                            }
                        })
                    }
                }
            }
            other => json!({
                "jsonrpc": "2.0",
                "id": id,
                "error": { "code": -32601, "message": format!("Method not found: {other}") }
            }),
        };

        write_json_line(&mut stdout, &response).await?;
    }
    Ok(())
}
