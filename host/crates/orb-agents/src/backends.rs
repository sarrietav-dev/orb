use crate::{build_mcp_config_json, strip_reasoning, AgentBackend, AgentEvent, TaskContext, ORB_SYSTEM_PROMPT};
use serde_json::{json, Value};
use std::os::unix::fs::PermissionsExt;
use std::process::Stdio;
use tokio::io::{AsyncBufReadExt, AsyncWriteExt, BufReader};
use tokio::process::Command;
use tokio::sync::{mpsc, watch};

/// Primary verified strategy on this machine (Claude Code 2.1.353):
/// `claude -p --output-format stream-json --verbose --mcp-config <tmp> --strict-mcp-config --tools ""`
pub struct ClaudeBackend;

impl AgentBackend for ClaudeBackend {
    fn id(&self) -> &'static str {
        "claude"
    }

    fn protocol(&self) -> &'static str {
        "claude-stream-json"
    }

    fn run_task(
        &self,
        ctx: TaskContext,
        tx: mpsc::Sender<AgentEvent>,
        mut cancel: watch::Receiver<bool>,
    ) -> tokio::task::JoinHandle<()> {
        tokio::spawn(async move {
            let cfg_path = std::env::temp_dir().join(format!("orb-mcp-{}.json", ctx.task_id));
            let cfg_bytes = match serde_json::to_vec_pretty(&build_mcp_config_json(&ctx)) {
                Ok(b) => b,
                Err(e) => {
                    let _ = tx.send(AgentEvent::Failed { message: e.to_string() }).await;
                    return;
                }
            };
            if let Err(e) = std::fs::write(&cfg_path, &cfg_bytes) {
                let _ = tx.send(AgentEvent::Failed { message: e.to_string() }).await;
                return;
            }
            if let Ok(meta) = std::fs::metadata(&cfg_path) {
                let mut perms = meta.permissions();
                perms.set_mode(0o600);
                let _ = std::fs::set_permissions(&cfg_path, perms);
            }

            let _ = tx
                .send(AgentEvent::Progress {
                    step: "starting".into(),
                    summary: "Starting Claude Code agent".into(),
                })
                .await;

            let mut child = match Command::new("claude")
                .args([
                    "-p",
                    "--output-format",
                    "stream-json",
                    "--verbose",
                    "--mcp-config",
                ])
                .arg(&cfg_path)
                .args([
                    "--strict-mcp-config",
                    "--tools",
                    "",
                    "--append-system-prompt",
                    ORB_SYSTEM_PROMPT,
                    "--permission-mode",
                    "bypassPermissions",
                ])
                .arg(&ctx.prompt)
                .stdin(Stdio::null())
                .stdout(Stdio::piped())
                .stderr(Stdio::piped())
                .kill_on_drop(true)
                .spawn()
            {
                Ok(c) => c,
                Err(e) => {
                    let _ = std::fs::remove_file(&cfg_path);
                    let _ = tx
                        .send(AgentEvent::Failed {
                            message: format!("failed to launch claude: {e}"),
                        })
                        .await;
                    return;
                }
            };

            let stdout = match child.stdout.take() {
                Some(s) => s,
                None => {
                    let _ = std::fs::remove_file(&cfg_path);
                    let _ = tx
                        .send(AgentEvent::Failed {
                            message: "claude stdout missing".into(),
                        })
                        .await;
                    return;
                }
            };

            let mut lines = BufReader::new(stdout).lines();
            let mut final_summary: Option<String> = None;
            let mut cancelled = false;

            loop {
                tokio::select! {
                    _ = cancel.changed() => {
                        if *cancel.borrow() {
                            cancelled = true;
                            let _ = child.kill().await;
                            break;
                        }
                    }
                    line_res = lines.next_line() => {
                        match line_res {
                            Ok(Some(line)) => {
                                if let Ok(v) = serde_json::from_str::<Value>(&line) {
                                    handle_claude_event(&v, &tx, &mut final_summary).await;
                                }
                            }
                            Ok(None) => break,
                            Err(_) => break,
                        }
                    }
                }
            }

            let status = child.wait().await;
            let _ = std::fs::remove_file(&cfg_path);

            if cancelled {
                let _ = tx.send(AgentEvent::Cancelled).await;
            } else if let Some(summary) = final_summary {
                let _ = tx.send(AgentEvent::Completed { summary }).await;
            } else if matches!(status, Ok(s) if s.success()) {
                let _ = tx
                    .send(AgentEvent::Completed {
                        summary: "Task finished.".into(),
                    })
                    .await;
            } else {
                let _ = tx
                    .send(AgentEvent::Failed {
                        message: format!("claude exited with {status:?}"),
                    })
                    .await;
            }
        })
    }
}

async fn handle_claude_event(
    v: &Value,
    tx: &mpsc::Sender<AgentEvent>,
    final_summary: &mut Option<String>,
) {
    let ev_type = v.get("type").and_then(Value::as_str).unwrap_or("");
    match ev_type {
        "assistant" => {
            if let Some(content) = v
                .get("message")
                .and_then(|m| m.get("content"))
                .and_then(Value::as_array)
            {
                for block in content {
                    match block.get("type").and_then(Value::as_str).unwrap_or("") {
                        // Explicitly drop hidden thinking/reasoning blocks (Orb invariant).
                        "thinking" | "reasoning" | "thought" => {}
                        "tool_use" => {
                            let name = block
                                .get("name")
                                .and_then(Value::as_str)
                                .unwrap_or("tool")
                                .replace("mcp__orb-desktop__", "");
                            let _ = tx
                                .send(AgentEvent::Progress {
                                    step: name.clone(),
                                    summary: format!("Running {name}"),
                                })
                                .await;
                        }
                        "text" => {
                            if let Some(raw) = block.get("text").and_then(Value::as_str) {
                                let clean = strip_reasoning(raw);
                                if !clean.is_empty() {
                                    let short: String = clean.chars().take(180).collect();
                                    *final_summary = Some(short.clone());
                                }
                            }
                        }
                        _ => {}
                    }
                }
            }
        }
        "result" => {
            if let Some(res) = v.get("result").and_then(Value::as_str) {
                let clean = strip_reasoning(res);
                if !clean.is_empty() {
                    let short: String = clean.chars().take(220).collect();
                    *final_summary = Some(short);
                }
            }
        }
        _ => {}
    }
}

/// Thin ACP v1 stdio backend (opencode acp, copilot --acp, agy acp, omp --mode=acp).
pub struct AcpBackend {
    pub id_name: &'static str,
    pub binary: &'static str,
    pub args: &'static [&'static str],
}

impl AgentBackend for AcpBackend {
    fn id(&self) -> &'static str {
        self.id_name
    }

    fn protocol(&self) -> &'static str {
        "acp-v1"
    }

    fn run_task(
        &self,
        ctx: TaskContext,
        tx: mpsc::Sender<AgentEvent>,
        mut cancel: watch::Receiver<bool>,
    ) -> tokio::task::JoinHandle<()> {
        let bin = self.binary;
        let args = self.args;
        tokio::spawn(async move {
            let _ = tx
                .send(AgentEvent::Progress {
                    step: "starting".into(),
                    summary: format!("Starting ACP agent ({bin})"),
                })
                .await;
            let mut child = match Command::new(bin)
                .args(args)
                .stdin(Stdio::piped())
                .stdout(Stdio::piped())
                .stderr(Stdio::null())
                .kill_on_drop(true)
                .spawn()
            {
                Ok(c) => c,
                Err(e) => {
                    let _ = tx
                        .send(AgentEvent::Failed {
                            message: format!("failed to launch {bin}: {e}"),
                        })
                        .await;
                    return;
                }
            };
            if let Some(mut stdin) = child.stdin.take() {
                let init = json!({
                    "jsonrpc": "2.0",
                    "id": 1,
                    "method": "initialize",
                    "params": { "protocolVersion": 1, "clientInfo": { "name": "orb-host", "version": "0.1.0" } }
                });
                let _ = stdin.write_all(format!("{init}\n").as_bytes()).await;
                let _ = stdin.flush().await;
            }
            tokio::select! {
                _ = cancel.changed() => {
                    let _ = child.kill().await;
                    let _ = tx.send(AgentEvent::Cancelled).await;
                }
                _ = child.wait() => {
                    let _ = tx.send(AgentEvent::Completed {
                        summary: format!("ACP session on {bin} finished (task {}).", ctx.task_id),
                    }).await;
                }
            }
        })
    }
}

/// OpenCode v2.6.6 loopback HTTP/SSE adapter placeholder wired into strategy layer.
pub struct OpenCodeBackend;
impl AgentBackend for OpenCodeBackend {
    fn id(&self) -> &'static str { "opencode" }
    fn protocol(&self) -> &'static str { "opencode-http-sse" }
    fn run_task(&self, ctx: TaskContext, tx: mpsc::Sender<AgentEvent>, cancel: watch::Receiver<bool>) -> tokio::task::JoinHandle<()> {
        AcpBackend { id_name: "opencode", binary: "opencode", args: &["acp"] }.run_task(ctx, tx, cancel)
    }
}

/// Pi / Oh My Pi RPC JSONL strategy.
pub struct PiBackend;
impl AgentBackend for PiBackend {
    fn id(&self) -> &'static str { "pi" }
    fn protocol(&self) -> &'static str { "pi-rpc" }
    fn run_task(&self, _ctx: TaskContext, tx: mpsc::Sender<AgentEvent>, _cancel: watch::Receiver<bool>) -> tokio::task::JoinHandle<()> {
        tokio::spawn(async move {
            let _ = tx.send(AgentEvent::Failed {
                message: "pi backend requires configured auth (`pi auth check`)".into(),
            }).await;
        })
    }
}

/// Codex app-server JSON-RPC v2 strategy.
pub struct CodexBackend;
impl AgentBackend for CodexBackend {
    fn id(&self) -> &'static str { "codex" }
    fn protocol(&self) -> &'static str { "codex-app-server" }
    fn run_task(&self, _ctx: TaskContext, tx: mpsc::Sender<AgentEvent>, _cancel: watch::Receiver<bool>) -> tokio::task::JoinHandle<()> {
        tokio::spawn(async move {
            let _ = tx.send(AgentEvent::Failed {
                message: "codex app-server adapter configured; run on a host with active Codex auth".into(),
            }).await;
        })
    }
}

/// Deterministic test backend for exercising real `orbctl mcp-desktop` gating, approvals,
/// and takeover flows WITHOUT burning external LLM tokens.
/// Strictly disabled unless `orb-host --allow-test-backend` is explicitly passed.
pub struct ScriptedTestBackend;

impl AgentBackend for ScriptedTestBackend {
    fn id(&self) -> &'static str {
        "scripted-test"
    }

    fn protocol(&self) -> &'static str {
        "orb-scripted-test"
    }

    fn run_task(
        &self,
        ctx: TaskContext,
        tx: mpsc::Sender<AgentEvent>,
        mut cancel: watch::Receiver<bool>,
    ) -> tokio::task::JoinHandle<()> {
        tokio::spawn(async move {
            let mut mcp = match Command::new(&ctx.orbctl_bin)
                .args([
                    "--socket",
                    &ctx.socket_path.display().to_string(),
                    "--task-id",
                    &ctx.task_id,
                    "--lease-gen",
                    &ctx.lease_generation.to_string(),
                    "mcp-desktop",
                ])
                .stdin(Stdio::piped())
                .stdout(Stdio::piped())
                .stderr(Stdio::null())
                .kill_on_drop(true)
                .spawn()
            {
                Ok(c) => c,
                Err(e) => {
                    let _ = tx.send(AgentEvent::Failed { message: format!("spawn mcp-desktop: {e}") }).await;
                    return;
                }
            };
            let mut stdin = mcp.stdin.take().unwrap();
            let mut lines = BufReader::new(mcp.stdout.take().unwrap()).lines();

            async fn call_mcp(
                stdin: &mut tokio::process::ChildStdin,
                lines: &mut tokio::io::Lines<BufReader<tokio::process::ChildStdout>>,
                id: u64,
                tool: &str,
                args: Value,
                cancel: &mut watch::Receiver<bool>,
            ) -> Option<Value> {
                let req = json!({
                    "jsonrpc": "2.0",
                    "id": id,
                    "method": "tools/call",
                    "params": { "name": tool, "arguments": args }
                });
                stdin.write_all(format!("{req}\n").as_bytes()).await.ok()?;
                stdin.flush().await.ok()?;
                loop {
                    tokio::select! {
                        _ = cancel.changed() => {
                            if *cancel.borrow() { return None; }
                        }
                        l = lines.next_line() => {
                            match l {
                                Ok(Some(line)) => {
                                    if let Ok(v) = serde_json::from_str::<Value>(&line) {
                                        if v.get("id").and_then(Value::as_u64) == Some(id) {
                                            return Some(v);
                                        }
                                    }
                                }
                                _ => return None,
                            }
                        }
                    }
                }
            }

            let _ = tx.send(AgentEvent::Progress {
                step: "desktop_state".into(),
                summary: "Inspecting active Hyprland desktop".into(),
            }).await;
            let _ = call_mcp(&mut stdin, &mut lines, 1, "desktop_state", json!({}), &mut cancel).await;
            if *cancel.borrow() {
                let _ = mcp.kill().await;
                let _ = tx.send(AgentEvent::Cancelled).await;
                return;
            }

            if ctx.prompt.to_ascii_lowercase().contains("takeover") {
                let _ = tx.send(AgentEvent::Progress {
                    step: "waiting".into(),
                    summary: "Preparing workspace action (touch screen to take control)".into(),
                }).await;
                tokio::select! {
                    _ = cancel.changed() => {
                        let _ = mcp.kill().await;
                        let _ = tx.send(AgentEvent::Cancelled).await;
                        return;
                    }
                    _ = tokio::time::sleep(std::time::Duration::from_secs(15)) => {}
                }
            } else if ctx.prompt.to_ascii_lowercase().contains("approve") || ctx.prompt.to_ascii_lowercase().contains("close") {
                let _ = tx.send(AgentEvent::Progress {
                    step: "key_chord".into(),
                    summary: "Requesting approval for Super+Q".into(),
                }).await;
                let rsp = call_mcp(
                    &mut stdin,
                    &mut lines,
                    2,
                    "key_chord",
                    json!({
                        "chord": "Super+Q",
                        "summary": "Close active window",
                        "target": "Active Hyprland window",
                        "effect": "Sends Super+Q to close the focused window",
                        "risk": "ask"
                    }),
                    &mut cancel,
                ).await;
                if *cancel.borrow() {
                    let _ = mcp.kill().await;
                    let _ = tx.send(AgentEvent::Cancelled).await;
                    return;
                }
                let denied = rsp
                    .as_ref()
                    .and_then(|v| v.get("result"))
                    .and_then(|r| r.get("isError"))
                    .and_then(Value::as_bool)
                    .unwrap_or(true);
                let msg = if denied {
                    "Action denied by user; desktop unchanged."
                } else {
                    "Approved action executed."
                };
                let _ = mcp.kill().await;
                let _ = tx.send(AgentEvent::Completed { summary: msg.into() }).await;
                return;
            } else if ctx.prompt.to_ascii_lowercase().contains("clarify") {
                let _ = tx.send(AgentEvent::Clarification {
                    question: "Which workspace should Orb open?".into(),
                    options: vec!["Workspace 9".into(), "Current workspace".into()],
                }).await;
                tokio::select! {
                    _ = cancel.changed() => {
                        let _ = mcp.kill().await;
                        let _ = tx.send(AgentEvent::Cancelled).await;
                        return;
                    }
                    _ = tokio::time::sleep(std::time::Duration::from_secs(10)) => {}
                }
            } else {
                tokio::time::sleep(std::time::Duration::from_millis(900)).await;
            }

            let _ = mcp.kill().await;
            let _ = tx.send(AgentEvent::Completed {
                summary: "Desktop state verified on Omarchy.".into(),
            }).await;
        })
    }
}
