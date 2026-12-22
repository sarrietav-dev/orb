use std::os::unix::fs::PermissionsExt;
use std::path::PathBuf;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::Arc;

use anyhow::{Context, Result};
use clap::Parser;
use orb_host::discovery::discover_agents;
use orb_host::hypr::{detect_instance_signature, list_outputs};
use orb_host::default_socket_path;
use orb_protocol::{
    parse_request, read_bounded_line, write_json_line, LeaseOwner, LeaseState, ProtocolError,
    RpcEvent, RpcResponse, ERR_INVALID_JSON, ERR_INVALID_PARAMS, ERR_LINE_TOO_LONG,
    ERR_UNKNOWN_METHOD, ERR_UNSUPPORTED_VERSION, PROTOCOL_VERSION,
};
use orb_tools::{inject_text, is_session_locked, FocusObserver};
use serde_json::json;
use tokio::io::BufReader;
use tokio::net::{UnixListener, UnixStream};
use tokio::sync::{broadcast, Mutex};

#[derive(Parser)]
#[command(name = "orb-host", version, about = "Orb host daemon (Phase 1+ Rust service)")]
struct Cli {
    /// Override Unix socket path (defaults to $XDG_RUNTIME_DIR/orb/orb.sock)
    #[arg(long)]
    socket: Option<PathBuf>,
}

struct HostState {
    seq: AtomicU64,
    lease: Mutex<LeaseState>,
    focus: Mutex<FocusObserver>,
    events_tx: broadcast::Sender<RpcEvent>,
    history: Mutex<Vec<RpcEvent>>,
}

impl HostState {
    fn new() -> Self {
        let (events_tx, _) = broadcast::channel(256);
        Self {
            seq: AtomicU64::new(0),
            lease: Mutex::new(LeaseState {
                owner: LeaseOwner::None,
                generation: 0,
                task_id: None,
            }),
            focus: Mutex::new(FocusObserver::new()),
            events_tx,
            history: Mutex::new(Vec::new()),
        }
    }

    async fn emit(&self, event: &str, task_id: Option<String>, data: serde_json::Value) -> RpcEvent {
        let seq = self.seq.fetch_add(1, Ordering::SeqCst) + 1;
        let ev = RpcEvent::new(event, seq, task_id, data);
        {
            let mut h = self.history.lock().await;
            if h.len() >= 256 {
                h.remove(0);
            }
            h.push(ev.clone());
        }
        let _ = self.events_tx.send(ev.clone());
        ev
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

async fn handle_client(stream: UnixStream, state: Arc<HostState>) {
    if let Err(e) = verify_peer_uid(&stream) {
        tracing::warn!(error = %e, "unauthorized unix socket peer");
        return;
    }

    let (rd, mut wr) = stream.into_split();
    let mut reader = BufReader::new(rd);
    let mut ev_rx = state.events_tx.subscribe();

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

                let rsp = match req.method.as_str() {
                    "hello" => {
                        let outputs = list_outputs();
                        let hypr_sig = detect_instance_signature();
                        let lease = state.lease.lock().await.clone();
                        let focus = state.focus.lock().await.current().clone();
                        let latest_seq = state.seq.load(Ordering::SeqCst);
                        RpcResponse::ok(req.id, json!({
                            "protocol_version": PROTOCOL_VERSION,
                            "server": "orb-host-rs",
                            "version": env!("CARGO_PKG_VERSION"),
                            "phase": 2,
                            "hyprland_instance": hypr_sig,
                            "outputs": outputs,
                            "lease": lease,
                            "focus": focus,
                            "latest_seq": latest_seq,
                            "features": ["stream-viewer", "agent-discovery", "focus-observer", "input-text"],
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
                        let Some(text) = req.params.get("text").and_then(|v| v.as_str()) else {
                            let rsp = RpcResponse::err(req.id, ERR_INVALID_PARAMS, "missing string param 'text'");
                            if write_json_line(&mut wr, &rsp).await.is_err() { break; }
                            continue;
                        };
                        let expected_epoch = req.params.get("expected_focus_epoch").and_then(|v| v.as_u64());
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
                            Ok(()) => RpcResponse::ok(req.id, json!({
                                "ok": true,
                                "epoch": focus_snap.epoch,
                                "xwayland": focus_snap.xwayland,
                            })),
                            Err(e) => RpcResponse::err(req.id, e.code(), e.to_string()),
                        }
                    }
                    "host.status" => {
                        let outputs = list_outputs();
                        let hypr_sig = detect_instance_signature();
                        let agents = discover_agents();
                        let lease = state.lease.lock().await.clone();
                        RpcResponse::ok(req.id, json!({
                            "hyprland_instance": hypr_sig,
                            "outputs": outputs,
                            "lease": lease,
                            "latest_seq": state.seq.load(Ordering::SeqCst),
                            "agent_selected": agents.selected,
                            "omarchy_default_agent": agents.omarchy_default,
                            "ollama": agents.ollama,
                        }))
                    }
                    "events.resume" => {
                        let last_seq = req.params.get("last_seq").and_then(|v| v.as_u64()).unwrap_or(0);
                        let history = state.history.lock().await;
                        let missed: Vec<_> = history.iter().filter(|e| e.seq > last_seq).cloned().collect();
                        let gap = history.first().map(|e| last_seq > 0 && last_seq + 1 < e.seq).unwrap_or(false);
                        RpcResponse::ok(req.id, json!({
                            "events": missed,
                            "gap": gap,
                            "latest_seq": state.seq.load(Ordering::SeqCst),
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
}

#[tokio::main]
async fn main() -> Result<()> {
    tracing_subscriber::fmt()
        .with_env_filter(
            tracing_subscriber::EnvFilter::try_from_default_env()
                .unwrap_or_else(|_| "orb_host=info".into()),
        )
        .with_writer(std::io::stderr)
        .init();

    let cli = Cli::parse();
    let sock_path = cli.socket.unwrap_or_else(default_socket_path);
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

    tracing::info!(socket = %sock_path.display(), "orb-host listening (mode 0600)");
    let state = Arc::new(HostState::new());
    state.emit("host.started", None, json!({"version": env!("CARGO_PKG_VERSION")})).await;

    // Lightweight background focus observer polling every 350 ms so Android receives focus.changed
    // without blocking RPC handlers.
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
