use serde::{Deserialize, Serialize};
use std::path::PathBuf;
use std::process::Command;

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct AgentInfo {
    pub omarchy_id: String,
    pub display_name: String,
    pub strategy: String,
    pub binary: String,
    pub installed: bool,
    pub version: Option<String>,
    pub is_omarchy_default: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct OllamaInfo {
    pub installed: bool,
    pub version: Option<String>,
    pub models: Vec<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct AgentDiscoveryReport {
    pub omarchy_default: Option<String>,
    pub selected: Option<AgentInfo>,
    pub agents: Vec<AgentInfo>,
    pub ollama: OllamaInfo,
}

const CATALOG: &[(&str, &str, &str, &str)] = &[
    ("opencode", "OpenCode", "opencode", "opencode"),
    ("claude", "Claude Code", "claude", "claude"),
    ("codex", "Codex", "codex", "codex"),
    ("omp", "Oh My Pi", "acp", "omp"),
    ("pi", "Pi", "pi", "pi"),
    ("local", "Local model (Pi)", "pi", "pi"),
    ("agy", "Antigravity", "acp", "agy"),
    ("copilot", "GitHub Copilot", "acp", "copilot"),
    ("kilo", "Kilo", "opencode", "kilo"),
    ("cursor-agent", "Cursor CLI", "headless-jsonl-candidate", "cursor-agent"),
    ("dsh", "DeepSeek Harness", "headless-jsonl-candidate", "dsh"),
    ("crush", "Crush", "unsupported-tui-only", "crush"),
    ("grok", "Grok Build", "unsupported-tui-only", "grok"),
    ("hermes", "Hermes", "unsupported-tui-only", "hermes"),
    ("openclaw", "OpenClaw", "unsupported-tui-only", "openclaw"),
    ("ori", "Ori", "unsupported-tui-only", "ori"),
    ("muse", "Muse Code", "unsupported-tui-only", "muse"),
    ("kimi", "Kimi Code", "unsupported-tui-only", "kimi"),
    ("qwen", "Qwen Code", "unsupported-tui-only", "qwen"),
    ("mcode", "MiniMax Code", "unsupported-tui-only", "mcode"),
    ("freebuff", "Freebuff", "unsupported-tui-only", "freebuff"),
    ("devin", "Devin", "unsupported-tui-only", "devin"),
    ("amp", "Amp", "unsupported-tui-only", "amp"),
];

pub fn which_binary(name: &str) -> Option<PathBuf> {
    let out = Command::new("which").arg(name).output().ok()?;
    if !out.status.success() {
        return None;
    }
    let s = String::from_utf8_lossy(&out.stdout).trim().to_string();
    if s.is_empty() { None } else { Some(PathBuf::from(s)) }
}

fn read_version(bin: &str) -> Option<String> {
    let out = Command::new(bin).arg("--version").output().ok()?;
    let text = String::from_utf8_lossy(&out.stdout);
    let line = text.lines().next().unwrap_or("").trim();
    if line.is_empty() { None } else { Some(line.to_string()) }
}

fn read_omarchy_default() -> Option<String> {
    if let Ok(home) = std::env::var("HOME") {
        let p = PathBuf::from(home).join(".config/omarchy/defaults/agent");
        if let Ok(s) = std::fs::read_to_string(p) {
            let trimmed = s.trim();
            if !trimmed.is_empty() {
                return Some(trimmed.to_string());
            }
        }
    }
    let out = Command::new("omarchy").args(["default", "agent"]).output().ok()?;
    if !out.status.success() {
        return None;
    }
    let trimmed = String::from_utf8_lossy(&out.stdout).trim().to_string();
    if trimmed.is_empty() { None } else { Some(trimmed) }
}

fn discover_ollama() -> OllamaInfo {
    if which_binary("ollama").is_none() {
        return OllamaInfo {
            installed: false,
            version: None,
            models: vec![],
        };
    }
    let version = read_version("ollama");
    let models = Command::new("ollama")
        .arg("list")
        .output()
        .ok()
        .filter(|o| o.status.success())
        .map(|o| {
            String::from_utf8_lossy(&o.stdout)
                .lines()
                .skip(1)
                .filter_map(|l| l.split_whitespace().next().map(str::to_string))
                .collect()
        })
        .unwrap_or_default();
    OllamaInfo {
        installed: true,
        version,
        models,
    }
}

pub fn discover_agents() -> AgentDiscoveryReport {
    let omarchy_default = read_omarchy_default();
    let mut agents = Vec::with_capacity(CATALOG.len());

    for &(id, display_name, strategy, binary) in CATALOG {
        let installed = which_binary(binary).is_some();
        let version = if installed { read_version(binary) } else { None };
        let is_omarchy_default = omarchy_default.as_deref() == Some(id);
        agents.push(AgentInfo {
            omarchy_id: id.to_string(),
            display_name: display_name.to_string(),
            strategy: strategy.to_string(),
            binary: binary.to_string(),
            installed,
            version,
            is_omarchy_default,
        });
    }

    let is_tier_ready = |a: &AgentInfo| {
        a.installed
            && !matches!(
                a.strategy.as_str(),
                "unsupported-tui-only" | "headless-jsonl-candidate"
            )
    };

    let selected = omarchy_default
        .as_deref()
        .and_then(|d| agents.iter().find(|a| a.omarchy_id == d && is_tier_ready(a)))
        .or_else(|| agents.iter().find(|a| is_tier_ready(a)))
        .cloned();

    AgentDiscoveryReport {
        omarchy_default,
        selected,
        agents,
        ollama: discover_ollama(),
    }
}
