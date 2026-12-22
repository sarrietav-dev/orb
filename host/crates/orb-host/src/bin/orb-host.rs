use std::collections::HashMap;
use std::os::unix::fs::PermissionsExt;
use std::path::PathBuf;
use std::sync::atomic::{AtomicUsize, Ordering};
use std::sync::Arc;

use anyhow::{Context, Result};
use clap::Parser;
use orb_agents::registry::select_backend;
use orb_agents::{AgentEvent, TaskContext};
use orb_host::default_socket_path;
use orb_host::discovery::discover_agents;
use orb_host::hypr::{detect_instance_signature, list_outputs};
use orb_policy::{
    classify_action, redact_event_payload, ApprovalDecision, ApprovalManager, JournalStore,
    LeaseManager, RiskDecision,
};
use orb_protocol::{
    parse_request, read_bounded_line, write_json_line, ProtocolError, RpcEvent, RpcResponse,
    ERR_CONFLICT, ERR_HOST_LOCKED, ERR_INVALID_JSON, ERR_INVALID_PARAMS, ERR_LINE_TOO_LONG,
    ERR_UNKNOWN_METHOD, ERR_UNSUPPORTED_VERSION, PROTOCOL_VERSION,
};
use orb_tools::{inject_text, is_session_locked, FocusObserver};
use serde_json::{json, Value};
use tokio::io::BufReader;
use tokio::net::{UnixListener, UnixStream};
use tokio::sync::{broadcast, mpsc, oneshot, watch, Mutex};
use uuid::Uuid;

#[derive(Parser)]
#[command(name = "orb-host", version, about = "Orb host daemon (Rust service)")]
struct Cli {
    /// Override Unix socket path (defaults to $XDG_RUNTIME_DIR/orb/orb.sock)
    #[arg(long)]
    socket: Option<PathBuf>,

    /// Override state directory for SQLite journal (defaults to $XDG_STATE_HOME/orb)
    #[arg(long)]
    state_dir: Option<PathBuf>,

    /// Explicitly select agent strategy (claude, opencode, copilot, agy, omp, pi, codex)
    #[arg(long)]
    agent: Option<String>,

    /// Allow deterministic scripted-test backend (for automated tests only)
    #[arg(long)]
    allow_test_backend: bool,
}

fn default_state_dir() -> PathBuf {
    if let Ok(s) = std::env::var("XDG_STATE_HOME") {
        if !s.trim().is_empty() {
            return PathBuf::from(s).join("orb");
        }
    }
    let home = std::env::var("HOME").unwrap_or_else(|_| "/tmp".into());
    PathBuf::from(home).join(".local/state/orb")
}

fn now_ms() -> i64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_millis() as i64)
        .unwrap_or(0)
}

struct ActiveTask {
    task_id: String,
    device_id: String,
    cancel_tx: watch::Sender<bool>,
    paused: bool,
}

const MAX_CLIENT_LOG_BATCH: usize = 50;
const MAX_CLIENT_LOG_FILE_BYTES: u64 = 5 * 1024 * 1024;

fn sanitize_log_field(raw: &str, max_chars: usize) -> String {
    let single_line: String = raw
        .chars()
        .map(|c| if c == '\n' || c == '\r' || c == '\0' { ' ' } else { c })
        .take(max_chars)
        .collect();
    if single_line.contains("-----BEGIN ") {
        return "[REDACTED PEM]".into();
    }
    single_line.trim().to_string()
}

fn append_client_logs(state_dir: &std::path::Path, device_id: &str, entries: &[Value]) -> Result<usize> {
    use std::io::Write;
    std::fs::create_dir_all(state_dir)?;
    let log_path = state_dir.join("client-logs.jsonl");
    if let Ok(meta) = std::fs::metadata(&log_path) {
        if meta.len() > MAX_CLIENT_LOG_FILE_BYTES {
            let rotated = state_dir.join("client-logs.jsonl.1");
            let _ = std::fs::rename(&log_path, rotated);
        }
    }
    let mut file = std::fs::OpenOptions::new()
        .create(true)
        .append(true)
        .open(&log_path)?;
    let mut perms = std::fs::metadata(&log_path)?.permissions();
    perms.set_mode(0o600);
    std::fs::set_permissions(&log_path, perms)?;

    let clean_dev = sanitize_log_field(device_id, 64);
    let mut accepted = 0usize;
    for entry in entries.iter().take(MAX_CLIENT_LOG_BATCH) {
        let ts_ms = entry.get("ts_ms").and_then(Value::as_u64).unwrap_or_else(|| now_ms().max(0) as u64);
        let level_raw = entry.get("level").and_then(Value::as_str).unwrap_or("INFO").to_ascii_uppercase();
        let level = match level_raw.as_str() {
            "WARN" | "WARNING" => "WARN",
            "ERROR" | "ERR" => "ERROR",
            _ => "INFO",
        };
        let tag = sanitize_log_field(entry.get("tag").and_then(Value::as_str).unwrap_or("Orb"), 32);
        let msg = sanitize_log_field(entry.get("message").and_then(Value::as_str).unwrap_or(""), 1024);
        let clean = redact_event_payload(&json!({
            "ts_ms": ts_ms,
            "device": clean_dev,
            "level": level,
            "tag": tag,
            "message": msg,
        }));
        writeln!(file, "{}", serde_json::to_string(&clean)?)?;
        tracing::info!(target: "orb_client", device = %clean_dev, level = %level, tag = %tag, msg = %msg, "android");
        accepted += 1;
    }
    file.flush()?;
    Ok(accepted)
}

struct HostState {
    socket_path: PathBuf,
    state_dir: PathBuf,
    orbctl_bin: PathBuf,
    preferred_agent: Option<String>,
    allow_test_backend: bool,
    journal: JournalStore,
    lease: Mutex<LeaseManager>,
    approvals: Mutex<ApprovalManager>,
    approval_waiters: Mutex<HashMap<String, oneshot::Sender<bool>>>,
    active_task: Mutex<Option<ActiveTask>>,
    focus: Mutex<FocusObserver>,
    events_tx: broadcast::Sender<RpcEvent>,
    connected_clients: AtomicUsize,
}

impl HostState {
    fn new(
        socket_path: PathBuf,
        state_dir: PathBuf,
        orbctl_bin: PathBuf,
        journal: JournalStore,
        preferred_agent: Option<String>,
        allow_test_backend: bool,
    ) -> Self {
        let (events_tx, _) = broadcast::channel(512);
        Self {
            socket_path,
            state_dir,
            orbctl_bin,
            preferred_agent,
            allow_test_backend,
            journal,
            lease: Mutex::new(LeaseManager::new()),
            approvals: Mutex::new(ApprovalManager::new()),
            approval_waiters: Mutex::new(HashMap::new()),
            active_task: Mutex::new(None),
            focus: Mutex::new(FocusObserver::new()),
            events_tx,
            connected_clients: AtomicUsize::new(0),
        }
    }

    async fn emit(&self, event: &str, task_id: Option<String>, data: Value) -> RpcEvent {
        let seq = self
            .journal
            .append_event(task_id.as_deref(), event, &data, now_ms())
            .unwrap_or(0)
            .max(0) as u64;
        let ev = RpcEvent::new(event, seq, task_id, data);
        let _ = self.events_tx.send(ev.clone());
        ev
    }

    async fn cancel_active_task(&self, reason: &str, mark_paused: bool) -> Option<String> {
        let active = {
            let mut slot = self.active_task.lock().await;
            if let Some(t) = slot.as_mut() {
                let _ = t.cancel_tx.send(true);
                t.paused = mark_paused;
                let tid = t.task_id.clone();
                if !mark_paused {
                    slot.take();
                }
                Some(tid)
            } else {
                None
            }
        };
        if let Some(tid) = active.clone() {
            {
                let mut appr = self.approvals.lock().await;
                appr.cancel_for_task(&tid);
            }
            {
                let mut waiters = self.approval_waiters.lock().await;
                for (_, tx) in waiters.drain() {
                    let _ = tx.send(false);
                }
            }
            let status = if mark_paused { "paused" } else { "cancelled" };
            let _ = self.journal.update_task_status(&tid, status, now_ms());
            if mark_paused {
                self.emit("task.paused", Some(tid.clone()), json!({ "reason": reason })).await;
            } else {
                self.emit("task.cancelled", Some(tid.clone()), json!({ "reason": reason })).await;
            }
        }
        active
    }
}

fn verify_peer_uid(stream: &UnixStream) -> Result<()> {
    let cred = stream.peer_cred().context("read SO_PEERCRED")?;
    let my_uid = unsafe { libc::geteuid() };
    anyhow::ensure!(
        cred.uid() == my_uid,
        "rejected peer uid {} (expected {})",
        cred.uid(),
        my_uid
    );
    Ok(())
}

fn resolve_orbctl_bin() -> PathBuf {
    if let Ok(exe) = std::env::current_exe() {
        let sibling = exe.with_file_name("orbctl");
        if sibling.exists() {
            return sibling;
        }
    }
    PathBuf::from("orbctl")
}

fn resolve_default_agent_id(preferred: Option<&str>) -> String {
    if let Some(p) = preferred.filter(|s| !s.trim().is_empty()) {
        return p.to_string();
    }
    if let Some(sel) = discover_agents().selected {
        return sel.omarchy_id;
    }
    "claude".into()
}

async fn spawn_agent_task(
    state: Arc<HostState>,
    task_id: String,
    device_id: String,
    prompt: String,
    lease_gen: u64,
    backend_override: Option<String>,
) -> Result<String> {
    let resolved = backend_override
        .unwrap_or_else(|| resolve_default_agent_id(state.preferred_agent.as_deref()));
    let backend = select_backend(Some(resolved.as_str()), state.allow_test_backend)
        .with_context(|| format!("requested agent backend '{resolved}' is unavailable or disallowed"))?;
    let backend_id = backend.id().to_string();
    tracing::info!(task_id = %task_id, backend = %backend_id, lease_gen, device = %device_id, "launching agent task");

    let (cancel_tx, cancel_rx) = watch::channel(false);
    {
        let mut slot = state.active_task.lock().await;
        *slot = Some(ActiveTask {
            task_id: task_id.clone(),
            device_id: device_id.clone(),
            cancel_tx,
            paused: false,
        });
    }

    let (ev_tx, mut ev_rx) = mpsc::channel::<AgentEvent>(64);
    let ctx = TaskContext {
        task_id: task_id.clone(),
        prompt,
        device_id,
        lease_generation: lease_gen,
        socket_path: state.socket_path.clone(),
        orbctl_bin: state.orbctl_bin.clone(),
    };
    let _handle = backend.run_task(ctx, ev_tx, cancel_rx);

    let st = state.clone();
    let tid = task_id.clone();
    tokio::spawn(async move {
        while let Some(ev) = ev_rx.recv().await {
            match ev {
                AgentEvent::Progress { step, summary } => {
                    st.emit("task.progress", Some(tid.clone()), json!({ "step": step, "summary": summary })).await;
                }
                AgentEvent::Clarification { question, options } => {
                    let _ = st.journal.update_task_status(&tid, "waiting_clarification", now_ms());
                    st.emit("clarification.requested", Some(tid.clone()), json!({ "question": question, "options": options })).await;
                }
                AgentEvent::Completed { summary } => {
                    let _ = st.journal.update_task_status(&tid, "completed", now_ms());
                    {
                        let mut slot = st.active_task.lock().await;
                        if slot.as_ref().map(|t| t.task_id.as_str()) == Some(tid.as_str()) {
                            slot.take();
                        }
                    }
                    let lease_proto = {
                        let mut lm = st.lease.lock().await;
                        lm.release_to_idle(Some(&tid));
                        lm.to_protocol_state()
                    };
                    st.emit("lease.changed", Some(tid.clone()), serde_json::to_value(&lease_proto).unwrap_or_default()).await;
                    st.emit("task.completed", Some(tid.clone()), json!({ "summary": summary })).await;
                    break;
                }
                AgentEvent::Failed { message } => {
                    let _ = st.journal.update_task_status(&tid, "failed", now_ms());
                    {
                        let mut slot = st.active_task.lock().await;
                        if slot.as_ref().map(|t| t.task_id.as_str()) == Some(tid.as_str()) {
                            slot.take();
                        }
                    }
                    let lease_proto = {
                        let mut lm = st.lease.lock().await;
                        lm.release_to_idle(Some(&tid));
                        lm.to_protocol_state()
                    };
                    st.emit("lease.changed", Some(tid.clone()), serde_json::to_value(&lease_proto).unwrap_or_default()).await;
                    st.emit("task.failed", Some(tid.clone()), json!({ "message": message })).await;
                    break;
                }
                AgentEvent::Cancelled => {
                    let lease_proto = {
                        let lm = st.lease.lock().await;
                        lm.to_protocol_state()
                    };
                    st.emit("lease.changed", Some(tid.clone()), serde_json::to_value(&lease_proto).unwrap_or_default()).await;
                    break;
                }
            }
        }
    });

    Ok(backend_id)
}

async fn start_task(
    state: Arc<HostState>,
    req_id: String,
    task_id: String,
    device_id: String,
    prompt: String,
    backend_label: String,
    backend_override: Option<String>,
) -> RpcResponse {
    let gen = state.lease.lock().await.acquire_agent(&task_id);
    let lease_proto = state.lease.lock().await.to_protocol_state();
    state.emit("lease.changed", Some(task_id.clone()), serde_json::to_value(&lease_proto).unwrap_or_default()).await;
    // Note: prompt text is NOT persisted in SQLite event journal (redacted!)
    state.emit("task.started", Some(task_id.clone()), json!({ "backend": backend_label })).await;
    match spawn_agent_task(state.clone(), task_id.clone(), device_id, prompt, gen, backend_override).await {
        Ok(bid) => RpcResponse::ok(req_id, json!({
            "task_id": task_id,
            "status": "running",
            "lease_generation": gen,
            "backend": bid,
        })),
        Err(e) => {
            let _ = state.journal.update_task_status(&task_id, "failed", now_ms());
            let lease_proto = {
                let mut lm = state.lease.lock().await;
                lm.release_to_idle(Some(&task_id));
                lm.to_protocol_state()
            };
            state.emit("lease.changed", Some(task_id.clone()), serde_json::to_value(&lease_proto).unwrap_or_default()).await;
            state.emit("task.failed", Some(task_id), json!({ "message": e.to_string() })).await;
            RpcResponse::err(req_id, "backend_unavailable", e.to_string())
        }
    }
}

async fn handle_client(stream: UnixStream, state: Arc<HostState>) {
    if let Err(e) = verify_peer_uid(&stream) {
        tracing::warn!(error = %e, "unauthorized unix socket peer");
        return;
    }

    let (rd, mut wr) = stream.into_split();
    let mut reader = BufReader::new(rd);
    let mut ev_rx = state.events_tx.subscribe();
    let mut is_rpc_client = false;
    let mut client_device_id = String::from("android-local");

    loop {
        tokio::select! {
            line_res = read_bounded_line(&mut reader) => {
                let line = match line_res {
                    Ok(l) => l,
                    Err(ProtocolError::Eof) => break,
                    Err(ProtocolError::LineTooLong) => {
                        let _ = write_json_line(&mut wr, &RpcResponse::err("", ERR_LINE_TOO_LONG, "line exceeds 256 KiB")).await;
                        continue;
                    }
                    Err(e) => {
                        tracing::debug!(error = %e, "client read error");
                        break;
                    }
                };
                if line.trim().is_empty() {
                    continue;
                }
                let req = match parse_request(&line) {
                    Ok(r) => r,
                    Err(ProtocolError::UnsupportedVersion(v)) => {
                        let _ = write_json_line(&mut wr, &RpcResponse::err("", ERR_UNSUPPORTED_VERSION, format!("unsupported protocol version {v}"))).await;
                        continue;
                    }
                    Err(e) => {
                        let _ = write_json_line(&mut wr, &RpcResponse::err("", ERR_INVALID_JSON, e.to_string())).await;
                        continue;
                    }
                };

                if req.method != "client.log" {
                    tracing::debug!(method = %req.method, id = %req.id, device = %client_device_id, "rpc request");
                }

                let rsp = match req.method.as_str() {
                    "hello" => {
                        if !is_rpc_client {
                            is_rpc_client = true;
                            state.connected_clients.fetch_add(1, Ordering::SeqCst);
                        }
                        if let Some(d) = req.params.get("device_id").and_then(Value::as_str) {
                            if !d.is_empty() {
                                client_device_id = d.to_string();
                            }
                        }
                        let outputs = list_outputs();
                        let hypr_sig = detect_instance_signature();
                        let lease = state.lease.lock().await.to_protocol_state();
                        let focus = state.focus.lock().await.current().clone();
                        let latest_seq = state.journal.events_since(0, 1000).ok()
                            .and_then(|v| v.last().map(|e| e.seq as u64)).unwrap_or(0);
                        let agents = discover_agents();
                        RpcResponse::ok(req.id, json!({
                            "protocol_version": PROTOCOL_VERSION,
                            "server": "orb-host-rs",
                            "version": env!("CARGO_PKG_VERSION"),
                            "phase": 3,
                            "hyprland_instance": hypr_sig,
                            "outputs": outputs,
                            "lease": lease,
                            "focus": focus,
                            "latest_seq": latest_seq,
                            "agent_selected": state.preferred_agent.clone().or_else(|| agents.selected.map(|a| a.omarchy_id)),
                            "features": [
                                "stream-viewer",
                                "agent-discovery",
                                "focus-observer",
                                "input-text",
                                "voice-agent",
                                "mediated-mcp",
                                "approvals",
                                "takeover"
                            ],
                        }))
                    }
                    "host.status" => {
                        let outputs = list_outputs();
                        let hypr_sig = detect_instance_signature();
                        let agents = discover_agents();
                        let lease = state.lease.lock().await.to_protocol_state();
                        RpcResponse::ok(req.id, json!({
                            "hyprland_instance": hypr_sig,
                            "outputs": outputs,
                            "lease": lease,
                            "agent_selected": state.preferred_agent.clone().or_else(|| agents.selected.map(|a| a.omarchy_id)),
                            "omarchy_default_agent": agents.omarchy_default,
                            "ollama": agents.ollama,
                        }))
                    }
                    "focus.get" => {
                        let changed = {
                            let mut obs = state.focus.lock().await;
                            let upd = obs.poll();
                            (upd, obs.current().clone())
                        };
                        if let Some(ev_state) = changed.0 {
                            state.emit("focus.changed", None, serde_json::to_value(&ev_state).unwrap_or_default()).await;
                        }
                        RpcResponse::ok(req.id, serde_json::to_value(&changed.1).unwrap_or_default())
                    }
                    "input.text" => {
                        let Some(text) = req.params.get("text").and_then(Value::as_str) else {
                            let rsp = RpcResponse::err(req.id, ERR_INVALID_PARAMS, "missing string param 'text'");
                            if write_json_line(&mut wr, &rsp).await.is_err() { break; }
                            continue;
                        };
                        let expected_epoch = req.params.get("expected_focus_epoch").and_then(Value::as_u64);
                        let (changed, focus_snap) = {
                            let mut obs = state.focus.lock().await;
                            let upd = obs.poll();
                            (upd, obs.current().clone())
                        };
                        if let Some(ev_state) = changed {
                            state.emit("focus.changed", None, serde_json::to_value(&ev_state).unwrap_or_default()).await;
                        }
                        let locked = is_session_locked();
                        match inject_text(text, expected_epoch, &focus_snap, locked) {
                            Ok(()) => {
                                tracing::debug!(bytes = text.len(), epoch = focus_snap.epoch, xwayland = focus_snap.xwayland, "input.text ok");
                                RpcResponse::ok(req.id, json!({
                                    "ok": true,
                                    "epoch": focus_snap.epoch,
                                    "xwayland": focus_snap.xwayland,
                                }))
                            }
                            Err(e) => {
                                tracing::warn!(bytes = text.len(), code = e.code(), error = %e, "input.text rejected");
                                RpcResponse::err(req.id, e.code(), e.to_string())
                            }
                        }
                    }
                    "events.resume" => {
                        let last_seq = req.params.get("last_seq").and_then(Value::as_i64).unwrap_or(0);
                        let entries = state.journal.events_since(last_seq, 256).unwrap_or_default();
                        let events: Vec<_> = entries.into_iter().map(|e| {
                            RpcEvent::new(e.event_type, e.seq as u64, e.task_id, e.payload)
                        }).collect();
                        let latest_seq = events.last().map(|e| e.seq).unwrap_or(last_seq.max(0) as u64);
                        RpcResponse::ok(req.id, json!({
                            "events": events,
                            "gap": false,
                            "latest_seq": latest_seq,
                        }))
                    }
                    "task.submit" => {
                        let prompt = req.params.get("prompt").and_then(Value::as_str).unwrap_or("").trim().to_string();
                        if prompt.is_empty() {
                            RpcResponse::err(req.id, ERR_INVALID_PARAMS, "missing non-empty 'prompt'")
                        } else if is_session_locked() {
                            RpcResponse::err(req.id, ERR_HOST_LOCKED, "host session is locked")
                        } else {
                            let client_task_id = req.params.get("client_task_id")
                                .and_then(Value::as_str)
                                .filter(|s| !s.is_empty())
                                .map(str::to_string)
                                .unwrap_or_else(|| format!("ct-{}", Uuid::new_v4().simple()));
                            let device_id = req.params.get("device_id")
                                .and_then(Value::as_str)
                                .filter(|s| !s.is_empty())
                                .map(str::to_string)
                                .unwrap_or_else(|| client_device_id.clone());
                            let replace = req.params.get("replace").and_then(Value::as_bool).unwrap_or(false);
                            let backend_override = req.params.get("backend").and_then(Value::as_str).map(str::to_string);

                            // Idempotency check BEFORE busy check
                            let new_tid = format!("t-{}", Uuid::new_v4().simple());
                            let backend_label = backend_override
                                .clone()
                                .unwrap_or_else(|| resolve_default_agent_id(state.preferred_agent.as_deref()));
                            tracing::info!(task_id = %new_tid, client_task_id = %client_task_id, backend = %backend_label, replace, "task.submit");
                            match state.journal.get_or_create_task(&new_tid, &client_task_id, &device_id, &backend_label, now_ms()) {
                                Ok((rec, false)) => {
                                    // Duplicate client_task_id returns existing task cleanly.
                                    RpcResponse::ok(req.id, json!({
                                        "task_id": rec.task_id,
                                        "client_task_id": rec.client_task_id,
                                        "status": rec.status,
                                        "deduplicated": true,
                                    }))
                                }
                                Ok((rec, true)) => {
                                    let active_existing = {
                                        let slot = state.active_task.lock().await;
                                        slot.as_ref().map(|t| t.task_id.clone())
                                    };
                                    if let Some(active_id) = active_existing {
                                        if !replace {
                                            let _ = state.journal.update_task_status(&rec.task_id, "cancelled", now_ms());
                                            RpcResponse::err(req.id, ERR_CONFLICT, format!("busy: active task {active_id}"))
                                        } else {
                                            state.cancel_active_task("replaced_by_user", false).await;
                                            start_task(state.clone(), req.id, rec.task_id, device_id, prompt, backend_label, backend_override).await
                                        }
                                    } else {
                                        start_task(state.clone(), req.id, rec.task_id, device_id, prompt, backend_label, backend_override).await
                                    }
                                }
                                Err(e) => RpcResponse::err(req.id, "internal", e.to_string()),
                            }
                        }
                    }
                    "task.status" => {
                        let tid = req.params.get("task_id").and_then(Value::as_str);
                        let task = tid.and_then(|id| state.journal.get_task(id).ok().flatten());
                        let lease = state.lease.lock().await.to_protocol_state();
                        RpcResponse::ok(req.id, json!({ "task": task, "lease": lease }))
                    }
                    "task.cancel" => {
                        let tid = state.cancel_active_task("user_cancelled", false).await;
                        let lease_proto = {
                            let mut lm = state.lease.lock().await;
                            lm.release_to_idle(tid.as_deref());
                            lm.to_protocol_state()
                        };
                        state.emit("lease.changed", tid.clone(), serde_json::to_value(&lease_proto).unwrap_or_default()).await;
                        RpcResponse::ok(req.id, json!({ "ok": true, "cancelled_task_id": tid, "lease": lease_proto }))
                    }
                    "task.resume" => {
                        let active_tid = {
                            let slot = state.active_task.lock().await;
                            slot.as_ref().map(|t| t.task_id.clone())
                        };
                        if let Some(tid) = active_tid {
                            let gen = state.lease.lock().await.acquire_agent(&tid);
                            let lease_proto = state.lease.lock().await.to_protocol_state();
                            let _ = state.journal.update_task_status(&tid, "running", now_ms());
                            state.emit("lease.changed", Some(tid.clone()), serde_json::to_value(&lease_proto).unwrap_or_default()).await;
                            state.emit("task.progress", Some(tid.clone()), json!({ "step": "resumed", "summary": "Agent resumed by user" })).await;
                            RpcResponse::ok(req.id, json!({ "ok": true, "task_id": tid, "lease_generation": gen }))
                        } else {
                            RpcResponse::err(req.id, "not_found", "no paused task to resume")
                        }
                    }
                    "input.takeover" => {
                        let reason = req.params.get("reason").and_then(Value::as_str).unwrap_or("user_touch");
                        let (new_gen, revoked_tid) = state.lease.lock().await.takeover(reason);
                        if revoked_tid.is_some() {
                            state.cancel_active_task("user_takeover", true).await;
                        }
                        let lease_proto = state.lease.lock().await.to_protocol_state();
                        state.emit("lease.changed", revoked_tid.clone(), serde_json::to_value(&lease_proto).unwrap_or_default()).await;
                        RpcResponse::ok(req.id, json!({
                            "ok": true,
                            "lease_generation": new_gen,
                            "revoked_task_id": revoked_tid,
                            "lease": lease_proto,
                        }))
                    }
                    "input.release" => {
                        let new_gen = state.lease.lock().await.release_to_idle(None);
                        let lease_proto = state.lease.lock().await.to_protocol_state();
                        state.emit("lease.changed", None, serde_json::to_value(&lease_proto).unwrap_or_default()).await;
                        RpcResponse::ok(req.id, json!({ "ok": true, "lease_generation": new_gen, "lease": lease_proto }))
                    }
                    "approval.respond" => {
                        let action_id = req.params.get("action_id").and_then(Value::as_str).unwrap_or("");
                        let task_id = req.params.get("task_id").and_then(Value::as_str).unwrap_or("");
                        let device_id = req.params.get("device_id").and_then(Value::as_str).unwrap_or(&client_device_id);
                        let decision_s = req.params.get("decision").and_then(Value::as_str).unwrap_or("deny");
                        let decision = match decision_s {
                            "approve_once" | "approve" => ApprovalDecision::ApproveOnce,
                            _ => ApprovalDecision::Deny,
                        };
                        let res = state.approvals.lock().await.respond(
                            action_id,
                            task_id,
                            device_id,
                            decision,
                            now_ms().max(0) as u64,
                        );
                        match res {
                            Ok(ticket) => {
                                let approved = decision == ApprovalDecision::ApproveOnce;
                                let _ = state.journal.record_approval(&ticket.action_id, &ticket.task_id, &ticket.device_id, &ticket.tool, decision_s, now_ms());
                                let waiter = state.approval_waiters.lock().await.remove(&ticket.action_id);
                                if let Some(tx) = waiter {
                                    let _ = tx.send(approved);
                                }
                                state.emit("approval.resolved", Some(ticket.task_id.clone()), json!({
                                    "action_id": ticket.action_id,
                                    "decision": decision_s,
                                })).await;
                                RpcResponse::ok(req.id, json!({ "ok": true, "approved": approved }))
                            }
                            Err(e) => RpcResponse::err(req.id, e.code(), e.to_string()),
                        }
                    }
                    "clarification.respond" => {
                        let task_id = req.params.get("task_id").and_then(Value::as_str).unwrap_or("").to_string();
                        let answer = req.params.get("answer").and_then(Value::as_str).unwrap_or("").to_string();
                        state.emit("task.progress", Some(task_id), json!({ "step": "clarified", "summary": format!("Clarification received: {answer}") })).await;
                        RpcResponse::ok(req.id, json!({ "ok": true }))
                    }
                    "client.log" => {
                        let device_id = req.params.get("device_id")
                            .and_then(Value::as_str)
                            .filter(|s| !s.is_empty())
                            .unwrap_or(&client_device_id);
                        let Some(entries) = req.params.get("entries").and_then(Value::as_array) else {
                            let rsp = RpcResponse::err(req.id, ERR_INVALID_PARAMS, "missing array param 'entries'");
                            if write_json_line(&mut wr, &rsp).await.is_err() { break; }
                            continue;
                        };
                        match append_client_logs(&state.state_dir, device_id, entries) {
                            Ok(accepted) => RpcResponse::ok(req.id, json!({ "ok": true, "accepted": accepted })),
                            Err(e) => RpcResponse::err(req.id, "internal", e.to_string()),
                        }
                    }
                    "internal.gate_action" => {
                        let task_id = req.params.get("task_id").and_then(Value::as_str).unwrap_or("");
                        let lease_gen = req.params.get("lease_generation").and_then(Value::as_u64).unwrap_or(0);
                        let tool = req.params.get("tool").and_then(Value::as_str).unwrap_or("");
                        let args = req.params.get("args").cloned().unwrap_or_else(|| json!({}));
                        let summary = req.params.get("summary").and_then(Value::as_str).unwrap_or(tool);
                        let target = req.params.get("target").and_then(Value::as_str).unwrap_or("desktop");
                        let effect = req.params.get("effect").and_then(Value::as_str).unwrap_or("desktop action");
                        let risk_hint = req.params.get("risk_hint").and_then(Value::as_str);

                        let locked = is_session_locked();
                        let lease_check = state.lease.lock().await.validate_agent_action(task_id, lease_gen, locked);
                        if let Err(e) = lease_check {
                            tracing::warn!(task_id = %task_id, lease_gen, tool = %tool, reason = %e, "gate_action lease rejected");
                            RpcResponse::ok(req.id, json!({ "allowed": false, "reason": e.to_string() }))
                        } else {
                            let sensitive = { state.focus.lock().await.current().sensitive };
                            let risk = classify_action(tool, &args, sensitive, risk_hint);
                            let detail = match tool {
                                "switch_workspace" => format!("workspace={}", args.get("workspace").and_then(Value::as_str).unwrap_or("")),
                                "focus_window" => format!("window={}", args.get("window").and_then(Value::as_str).unwrap_or("")),
                                "open_app" => format!("app={}", args.get("app").and_then(Value::as_str).unwrap_or("")),
                                "key_chord" => format!("chord={}", args.get("chord").and_then(Value::as_str).unwrap_or("")),
                                "open_url" => {
                                    let raw = args.get("url").and_then(Value::as_str).unwrap_or("");
                                    let origin = raw
                                        .find("://")
                                        .map(|idx| {
                                            let after = idx + 3;
                                            let end = raw[after..].find(['/', '?', '#']).map(|p| after + p).unwrap_or(raw.len());
                                            &raw[..end]
                                        })
                                        .unwrap_or("invalid");
                                    format!("url={origin}")
                                }
                                "type_text" => format!("bytes={}", args.get("text").and_then(Value::as_str).map(str::len).unwrap_or(0)),
                                _ => "-".to_string(),
                            };
                            tracing::info!(task_id = %task_id, lease_gen, tool = %tool, detail = %detail, ?risk, sensitive, "gate_action classified");
                            match risk {
                                RiskDecision::Deny => {
                                    state.emit("task.progress", Some(task_id.into()), json!({ "step": tool, "summary": format!("Blocked unsafe action: {tool}") })).await;
                                    RpcResponse::ok(req.id, json!({ "allowed": false, "reason": "denied_by_policy" }))
                                }
                                RiskDecision::Allow => {
                                    state.emit("task.progress", Some(task_id.into()), json!({ "step": tool, "summary": summary })).await;
                                    RpcResponse::ok(req.id, json!({ "allowed": true }))
                                }
                                RiskDecision::Ask => {
                                    let dev_id = {
                                        let slot = state.active_task.lock().await;
                                        slot.as_ref()
                                            .filter(|t| t.task_id == task_id)
                                            .map(|t| t.device_id.clone())
                                            .unwrap_or_else(|| client_device_id.clone())
                                    };
                                    let ticket = state.approvals.lock().await.create_ticket(
                                        task_id,
                                        dev_id,
                                        tool,
                                        summary,
                                        target,
                                        effect,
                                        60_000,
                                        now_ms().max(0) as u64,
                                    );
                                    let (tx, rx) = oneshot::channel();
                                    state.approval_waiters.lock().await.insert(ticket.action_id.clone(), tx);
                                    let _ = state.journal.update_task_status(task_id, "waiting_approval", now_ms());
                                    state.emit("approval.requested", Some(task_id.into()), json!({
                                        "action_id": ticket.action_id,
                                        "task_id": ticket.task_id,
                                        "tool": ticket.tool,
                                        "summary": ticket.summary,
                                        "target": ticket.target,
                                        "effect": ticket.effect,
                                        "expires_at_ms": ticket.expires_at_ms,
                                    })).await;

                                    let decision = tokio::time::timeout(std::time::Duration::from_secs(60), rx).await;
                                    let allowed = matches!(decision, Ok(Ok(true)));
                                    // Re-validate lease after waiting for approval!
                                    let lease_ok = state.lease.lock().await.validate_agent_action(task_id, lease_gen, is_session_locked()).is_ok();
                                    let _ = state.journal.update_task_status(task_id, "running", now_ms());
                                    if allowed && lease_ok {
                                        RpcResponse::ok(req.id, json!({ "allowed": true }))
                                    } else if !lease_ok {
                                        RpcResponse::ok(req.id, json!({ "allowed": false, "reason": "lease_revoked_while_waiting" }))
                                    } else {
                                        RpcResponse::ok(req.id, json!({ "allowed": false, "reason": "user_denied_or_timeout" }))
                                    }
                                }
                            }
                        }
                    }
                    "internal.emergency_stop" => {
                        let cancelled = state.cancel_active_task("emergency_stop", false).await;
                        let new_gen = state.lease.lock().await.release_to_idle(None);
                        let lease_proto = state.lease.lock().await.to_protocol_state();
                        state.emit("lease.changed", cancelled.clone(), serde_json::to_value(&lease_proto).unwrap_or_default()).await;
                        RpcResponse::ok(req.id, json!({
                            "ok": true,
                            "cancelled_task_id": cancelled,
                            "lease_generation": new_gen,
                        }))
                    }
                    "disconnect" => {
                        let _ = write_json_line(&mut wr, &RpcResponse::ok(req.id, json!({"ok": true}))).await;
                        break;
                    }
                    other => RpcResponse::err(req.id, ERR_UNKNOWN_METHOD, format!("unknown method: {other}")),
                };

                if write_json_line(&mut wr, &rsp).await.is_err() {
                    break;
                }
            }
            ev_res = ev_rx.recv() => {
                if let Ok(ev) = ev_res {
                    if write_json_line(&mut wr, &ev).await.is_err() {
                        break;
                    }
                }
            }
        }
    }

    // 5-second disconnect watchdog: if the last RPC client disconnects while an agent holds a lease,
    // pause the agent and revoke the lease if no client reconnects within 5 seconds.
    if is_rpc_client {
        let remaining = state.connected_clients.fetch_sub(1, Ordering::SeqCst).saturating_sub(1);
        tracing::info!(device = %client_device_id, remaining, "rpc client disconnected");
        if remaining == 0 {
            let st = state.clone();
            tokio::spawn(async move {
                tokio::time::sleep(std::time::Duration::from_secs(5)).await;
                if st.connected_clients.load(Ordering::SeqCst) == 0 {
                    let paused = st.lease.lock().await.pause_for_disconnect();
                    if let Some((tid, _)) = paused {
                        tracing::info!(task_id = %tid, "disconnect watchdog paused agent after 5s");
                        st.cancel_active_task("client_disconnected_5s", true).await;
                    }
                }
            });
        }
    }
}

#[tokio::main]
async fn main() -> Result<()> {
    tracing_subscriber::fmt()
        .with_env_filter(
            tracing_subscriber::EnvFilter::try_from_default_env()
                .unwrap_or_else(|_| "orb_host=debug,orb_agents=debug,orb_tools=debug,orb_client=info".into()),
        )
        .with_writer(std::io::stderr)
        .init();

    let cli = Cli::parse();
    let sock_path = cli.socket.unwrap_or_else(default_socket_path);
    let state_dir = cli.state_dir.unwrap_or_else(default_state_dir);
    let journal_path = state_dir.join("journal.sqlite");
    let journal = JournalStore::open(&journal_path)
        .with_context(|| format!("open journal {}", journal_path.display()))?;

    if let Some(parent) = sock_path.parent() {
        std::fs::create_dir_all(parent).with_context(|| format!("create {}", parent.display()))?;
        let mut perms = std::fs::metadata(parent)?.permissions();
        perms.set_mode(0o700);
        std::fs::set_permissions(parent, perms)?;
    }
    if sock_path.exists() {
        std::fs::remove_file(&sock_path).ok();
    }

    let listener = UnixListener::bind(&sock_path)
        .with_context(|| format!("bind unix socket {}", sock_path.display()))?;
    let mut perms = std::fs::metadata(&sock_path)?.permissions();
    perms.set_mode(0o600);
    std::fs::set_permissions(&sock_path, perms)?;

    let orbctl_bin = resolve_orbctl_bin();
    tracing::info!(socket = %sock_path.display(), journal = %journal_path.display(), "orb-host listening (mode 0600)");
    let state = Arc::new(HostState::new(
        sock_path.clone(),
        state_dir.clone(),
        orbctl_bin,
        journal,
        cli.agent,
        cli.allow_test_backend,
    ));
    state.emit("host.started", None, json!({"version": env!("CARGO_PKG_VERSION"), "phase": 3})).await;

    // Background focus observer polling every 350 ms so Android receives focus.changed
    {
        let st = state.clone();
        tokio::spawn(async move {
            let mut interval = tokio::time::interval(std::time::Duration::from_millis(350));
            loop {
                interval.tick().await;
                if st.events_tx.receiver_count() == 0 {
                    continue;
                }
                let updated = {
                    let mut obs = st.focus.lock().await;
                    obs.poll()
                };
                if let Some(f) = updated {
                    tracing::debug!(epoch = f.epoch, app_id = %f.app_id, state = %f.state, sensitive = f.sensitive, xwayland = f.xwayland, "focus.changed");
                    st.emit("focus.changed", None, serde_json::to_value(&f).unwrap_or_default()).await;
                }
            }
        });
    }

    loop {
        tokio::select! {
            accept_res = listener.accept() => {
                match accept_res {
                    Ok((stream, _)) => {
                        let st = state.clone();
                        tokio::spawn(async move {
                            handle_client(stream, st).await;
                        });
                    }
                    Err(e) => tracing::error!(error = %e, "accept error"),
                }
            }
            _ = tokio::signal::ctrl_c() => {
                tracing::info!("shutting down orb-host");
                break;
            }
        }
    }

    let _ = std::fs::remove_file(&sock_path);
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn client_logs_sanitize_cap_and_write_mode_0600() {
        let dir = std::env::temp_dir().join(format!("orb-log-test-{}", Uuid::new_v4().simple()));
        let mut entries = Vec::new();
        for i in 0..60 {
            entries.push(json!({
                "ts_ms": 1000 + i,
                "level": if i == 0 { "ERROR" } else { "INFO" },
                "tag": "OrbTest\nInjection",
                "message": if i == 0 { "-----BEGIN OPENSSH PRIVATE KEY----- secret" } else { "connected ok" },
            }));
        }
        let accepted = append_client_logs(&dir, "sebas-s24-fe", &entries).unwrap();
        assert_eq!(accepted, MAX_CLIENT_LOG_BATCH);
        let p = dir.join("client-logs.jsonl");
        let mode = std::fs::metadata(&p).unwrap().permissions().mode() & 0o777;
        assert_eq!(mode, 0o600);
        let content = std::fs::read_to_string(&p).unwrap();
        let lines: Vec<&str> = content.lines().collect();
        assert_eq!(lines.len(), MAX_CLIENT_LOG_BATCH);
        assert!(lines[0].contains("[REDACTED PEM]"));
        assert!(!lines[0].contains("BEGIN OPENSSH"));
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[tokio::test]
    async fn failed_start_releases_lease_and_marks_task_failed() {
        let dir = std::env::temp_dir();
        let state = Arc::new(HostState::new(
            dir.join("orb.sock"),
            dir.clone(),
            PathBuf::from("orbctl"),
            JournalStore::open_in_memory().unwrap(),
            None,
            false,
        ));
        state.journal.get_or_create_task("t-1", "ct-1", "dev-1", "no-such-backend", 100).unwrap();
        let rsp = start_task(
            state.clone(),
            "1".into(),
            "t-1".into(),
            "dev-1".into(),
            "hello".into(),
            "no-such-backend".into(),
            Some("no-such-backend".into()),
        )
        .await;
        assert_eq!(rsp.error.unwrap().code, "backend_unavailable");
        assert_eq!(state.lease.lock().await.to_protocol_state().owner, orb_protocol::LeaseOwner::None);
        assert_eq!(state.journal.get_task("t-1").unwrap().unwrap().status, "failed");
        assert!(state.active_task.lock().await.is_none());
    }
}
