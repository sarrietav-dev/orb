//! Multi-agent backend strategies for Orb (ADR-007 / ADR-008).
//!
//! All backends receive Orb's mediated MCP server (`orbctl mcp-desktop`) as their sole
//! desktop-action path, ensuring unified lease gating, approvals, and cancellation across
//! Claude Code, OpenCode, ACP agents, Pi/Oh My Pi, and Codex.

pub mod backends;
pub mod registry;

use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use std::path::PathBuf;
use tokio::sync::mpsc;

pub const ORB_SYSTEM_PROMPT: &str = "\
You are Orb, a concise desktop operator controlling an Omarchy/Hyprland desktop on behalf of the user.
Rules:
1. Use ONLY the provided `orb-desktop` MCP tools to inspect and interact with the desktop.
2. Inspect `desktop_state` first to see exact open `windows` (`address`, `class`, `title`, `workspace_id`).
3. Never launch an unrelated app or browser when the user named a specific app; report an error instead of opening other browsers.
4. To navigate inside an existing browser tab: `switch_workspace` -> `focus_window` -> `key_chord(\"Ctrl+L\")` -> `type_text(\"https://...\")` -> `key_chord(\"Return\")` -> `verify_state`. Use `open_url` only to open a new tab in the default browser.
5. Never emit chain-of-thought or internal reasoning. Report only short, factual observed status lines.
6. For destructive, privileged, external-sending, or sensitive actions, request approval cleanly via the tool's risk flag or let the host approval gate prompt the user.
7. If the request is genuinely ambiguous, ask one brief clarification question.
8. When finished, reply with a 1-sentence factual confirmation of what actually changed on screen.";

#[derive(Debug, Clone)]
pub struct TaskContext {
    pub task_id: String,
    pub prompt: String,
    pub device_id: String,
    pub lease_generation: u64,
    pub socket_path: PathBuf,
    pub orbctl_bin: PathBuf,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(tag = "type", rename_all = "snake_case")]
pub enum AgentEvent {
    Progress {
        step: String,
        summary: String,
    },
    Clarification {
        question: String,
        options: Vec<String>,
    },
    Completed {
        summary: String,
    },
    Failed {
        message: String,
    },
    Cancelled,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct BackendInfo {
    pub id: String,
    pub protocol: String,
    pub binary: String,
    pub installed: bool,
    pub version: Option<String>,
}

pub trait AgentBackend: Send + Sync {
    fn id(&self) -> &'static str;
    fn protocol(&self) -> &'static str;
    fn run_task(
        &self,
        ctx: TaskContext,
        tx: mpsc::Sender<AgentEvent>,
        cancel: tokio::sync::watch::Receiver<bool>,
    ) -> tokio::task::JoinHandle<()>;
}

/// Strips any hidden reasoning / chain-of-thought tags (`<thinking>...</thinking>`,
/// `<think>...</think>`, `<reasoning>...</reasoning>`) and collapses whitespace.
pub fn strip_reasoning(input: &str) -> String {
    let mut s = input.to_string();
    for tag in ["thinking", "think", "reasoning", "thought"] {
        let open = format!("<{tag}>");
        let close = format!("</{tag}>");
        while let Some(start) = s.find(&open) {
            if let Some(end_rel) = s[start..].find(&close) {
                let end = start + end_rel + close.len();
                s.replace_range(start..end, "");
            } else {
                s.truncate(start);
                break;
            }
        }
    }
    s.split_whitespace().collect::<Vec<_>>().join(" ")
}

/// Builds a strict MCP server config JSON pointing exclusively to `orbctl mcp-desktop`.
pub fn build_mcp_config_json(ctx: &TaskContext) -> Value {
    json!({
        "mcpServers": {
            "orb-desktop": {
                "command": ctx.orbctl_bin.display().to_string(),
                "args": [
                    "--socket", ctx.socket_path.display().to_string(),
                    "--task-id", ctx.task_id,
                    "--lease-gen", ctx.lease_generation.to_string(),
                    "mcp-desktop"
                ]
            }
        }
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn strip_reasoning_removes_hidden_tags_and_collapses_whitespace() {
        let raw = "<thinking>secret plan</thinking>\n  Opened   Calculator.  <think>more hidden</think>";
        assert_eq!(strip_reasoning(raw), "Opened Calculator.");

        let unclosed = "Checking window <reasoning>unclosed thoughts";
        assert_eq!(strip_reasoning(unclosed), "Checking window");
    }

    #[test]
    fn build_mcp_config_uses_exact_task_and_lease_gen() {
        let ctx = TaskContext {
            task_id: "t-42".into(),
            prompt: "check desktop".into(),
            device_id: "dev-1".into(),
            lease_generation: 7,
            socket_path: PathBuf::from("/tmp/orb.sock"),
            orbctl_bin: PathBuf::from("/usr/local/bin/orbctl"),
        };
        let cfg = build_mcp_config_json(&ctx);
        let srv = &cfg["mcpServers"]["orb-desktop"];
        assert_eq!(srv["command"], "/usr/local/bin/orbctl");
        let args: Vec<&str> = srv["args"]
            .as_array()
            .unwrap()
            .iter()
            .map(|v| v.as_str().unwrap())
            .collect();
        assert_eq!(
            args,
            vec!["--socket", "/tmp/orb.sock", "--task-id", "t-42", "--lease-gen", "7", "mcp-desktop"]
        );
    }
}
