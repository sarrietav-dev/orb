use std::path::PathBuf;

use anyhow::{Context, Result};
use clap::{Parser, Subcommand};
use orb_host::default_socket_path;
use orb_host::discovery::{discover_agents, which_binary};
use orb_host::hypr::{atspi_is_enabled, detect_instance_signature, list_outputs};
use orb_protocol::{read_bounded_line, ProtocolError, MAX_LINE_BYTES};
use serde_json::json;
use tokio::io::{AsyncWriteExt, BufReader};
use tokio::net::UnixStream;

#[derive(Parser)]
#[command(name = "orbctl", version, about = "Orb host control CLI")]
struct Cli {
    /// Override Unix socket path (defaults to $XDG_RUNTIME_DIR/orb/orb.sock)
    #[arg(long, global = true)]
    socket: Option<PathBuf>,

    #[command(subcommand)]
    command: Commands,
}

#[derive(Subcommand)]
enum Commands {
    /// Bridge UTF-8 JSON-Lines stdin/stdout to orb-host Unix socket (SSH exec entrypoint)
    Rpc {
        #[arg(long)]
        stdio: bool,
    },
    /// Inspect host prerequisites, Hyprland, Gliff, AT-SPI, and available Omarchy agents
    Doctor {
        #[arg(long)]
        json: bool,
    },
}

async fn run_rpc_stdio(sock_path: PathBuf) -> Result<()> {
    let stream = UnixStream::connect(&sock_path)
        .await
        .with_context(|| format!("connect to orb-host socket {}", sock_path.display()))?;
    let (sock_rd, mut sock_wr) = stream.into_split();
    let mut sock_reader = BufReader::new(sock_rd);
    let mut stdin_reader = BufReader::new(tokio::io::stdin());
    let mut stdout = tokio::io::stdout();

    let mut to_sock = tokio::spawn(async move {
        loop {
            match read_bounded_line(&mut stdin_reader).await {
                Ok(line) => {
                    if line.len() > MAX_LINE_BYTES {
                        continue;
                    }
                    if sock_wr.write_all(line.as_bytes()).await.is_err() {
                        break;
                    }
                    if sock_wr.write_all(b"\n").await.is_err() {
                        break;
                    }
                    if sock_wr.flush().await.is_err() {
                        break;
                    }
                }
                Err(ProtocolError::Eof) => {
                    let _ = sock_wr.shutdown().await;
                    break;
                }
                Err(_) => break,
            }
        }
    });

    let mut to_stdout = tokio::spawn(async move {
        loop {
            match read_bounded_line(&mut sock_reader).await {
                Ok(line) => {
                    if stdout.write_all(line.as_bytes()).await.is_err() {
                        break;
                    }
                    if stdout.write_all(b"\n").await.is_err() {
                        break;
                    }
                    if stdout.flush().await.is_err() {
                        break;
                    }
                }
                Err(_) => break,
            }
        }
    });

    tokio::select! {
        _ = &mut to_stdout => {
            to_sock.abort();
        }
        _ = &mut to_sock => {
            let _ = to_stdout.await;
        }
    }
    Ok(())
}

fn run_doctor(sock_path: PathBuf, as_json: bool) -> Result<()> {
    let hypr = detect_instance_signature();
    let outputs = list_outputs();
    let gliff = which_binary("gliff-server");
    let wtype = which_binary("wtype");
    let grim = which_binary("grim");
    let busctl = which_binary("busctl");
    let atspi = atspi_is_enabled();
    let discovery = discover_agents();
    let sock_exists = sock_path.exists();

    let report = json!({
        "socket_path": sock_path.display().to_string(),
        "orb_host_socket_present": sock_exists,
        "hyprland_instance": hypr,
        "outputs": outputs,
        "binaries": {
            "gliff-server": gliff.map(|p| p.display().to_string()),
            "wtype": wtype.map(|p| p.display().to_string()),
            "grim": grim.map(|p| p.display().to_string()),
            "busctl": busctl.map(|p| p.display().to_string()),
        },
        "atspi_is_enabled": atspi,
        "agents": {
            "omarchy_default": discovery.omarchy_default,
            "selected": discovery.selected,
            "installed_count": discovery.agents.iter().filter(|a| a.installed).count(),
            "ollama": discovery.ollama,
        }
    });

    if as_json {
        println!("{}", serde_json::to_string_pretty(&report)?);
    } else {
        println!("Orb Host Doctor");
        println!("  Hyprland instance : {}", report["hyprland_instance"].as_str().unwrap_or("MISSING"));
        println!("  Outputs           : {}", outputs.iter().map(|o| format!("{} ({}x{}@{})", o.name, o.width, o.height, o.scale)).collect::<Vec<_>>().join(", "));
        println!("  orb-host socket   : {} ({})", sock_path.display(), if sock_exists { "present" } else { "not running" });
        println!("  gliff-server      : {}", report["binaries"]["gliff-server"].as_str().unwrap_or("MISSING"));
        println!("  wtype             : {}", report["binaries"]["wtype"].as_str().unwrap_or("MISSING"));
        println!("  grim              : {}", report["binaries"]["grim"].as_str().unwrap_or("MISSING"));
        println!("  AT-SPI IsEnabled  : {:?}", atspi);
        println!("  Omarchy default   : {}", discovery.omarchy_default.as_deref().unwrap_or("(unset)"));
        if let Some(sel) = &discovery.selected {
            println!("  Selected agent    : {} -> {} ({})", sel.display_name, sel.strategy, sel.version.as_deref().unwrap_or("?"));
        }
        println!("  Ollama            : {}", if discovery.ollama.installed { format!("{} ({} models)", discovery.ollama.version.as_deref().unwrap_or("?"), discovery.ollama.models.len()) } else { "not installed".into() });
    }
    Ok(())
}

#[tokio::main]
async fn main() -> Result<()> {
    // Keep stdout strictly clean for JSON-Lines RPC mode.
    tracing_subscriber::fmt()
        .with_env_filter(tracing_subscriber::EnvFilter::from_default_env())
        .with_writer(std::io::stderr)
        .init();

    let cli = Cli::parse();
    let sock_path = cli.socket.unwrap_or_else(default_socket_path);

    match cli.command {
        Commands::Rpc { stdio } => {
            anyhow::ensure!(stdio, "only --stdio transport is supported");
            run_rpc_stdio(sock_path).await
        }
        Commands::Doctor { json } => run_doctor(sock_path, json),
    }
}
