use orb_protocol::OutputSummary;
use serde::{Deserialize, Serialize};
use serde_json::Value;
use std::process::Command;

#[derive(Debug, Clone)]
pub struct HyprEnv {
    pub instance_signature: Option<String>,
    pub xdg_runtime_dir: String,
    pub wayland_display: String,
    pub dbus_session_bus_address: String,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq, Default)]
pub struct ActiveWindow {
    pub address: String,
    pub class: String,
    pub title: String,
    pub workspace_id: i64,
    pub workspace_name: String,
    pub xwayland: bool,
    pub monitor: i64,
    pub pid: i64,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq, Default)]
pub struct WindowSummary {
    pub address: String,
    pub class: String,
    pub title: String,
    pub workspace_id: i64,
    pub workspace_name: String,
    pub at: [i64; 2],
    pub size: [i64; 2],
    pub focus_history_id: i64,
    pub xwayland: bool,
}

pub fn resolve_hypr_env() -> HyprEnv {
    let uid = std::env::var("UID")
        .ok()
        .filter(|s| !s.is_empty())
        .or_else(|| {
            let out = Command::new("id").arg("-u").output().ok()?;
            Some(String::from_utf8_lossy(&out.stdout).trim().to_string())
        })
        .unwrap_or_else(|| "1000".into());

    let xdg_runtime_dir = std::env::var("XDG_RUNTIME_DIR")
        .ok()
        .filter(|s| !s.trim().is_empty())
        .unwrap_or_else(|| format!("/run/user/{uid}"));

    let wayland_display = std::env::var("WAYLAND_DISPLAY")
        .ok()
        .filter(|s| !s.trim().is_empty())
        .unwrap_or_else(|| "wayland-1".into());

    let dbus_session_bus_address = std::env::var("DBUS_SESSION_BUS_ADDRESS")
        .ok()
        .filter(|s| !s.trim().is_empty())
        .unwrap_or_else(|| format!("unix:path={xdg_runtime_dir}/bus"));

    let instance_signature = detect_instance_signature();

    HyprEnv {
        instance_signature,
        xdg_runtime_dir,
        wayland_display,
        dbus_session_bus_address,
    }
}

pub fn detect_instance_signature() -> Option<String> {
    if let Ok(sig) = std::env::var("HYPRLAND_INSTANCE_SIGNATURE") {
        if !sig.trim().is_empty() {
            return Some(sig);
        }
    }
    let out = Command::new("hyprctl").arg("instances").output().ok()?;
    if !out.status.success() {
        return None;
    }
    String::from_utf8_lossy(&out.stdout)
        .lines()
        .find_map(|line| {
            line.strip_prefix("instance ")
                .map(|rest| rest.trim().trim_end_matches(':').to_string())
        })
}

pub fn query_json(cmd: &str) -> Option<Value> {
    let sig = detect_instance_signature()?;
    let out = Command::new("hyprctl")
        .args(["-i", &sig, "-j", cmd])
        .output()
        .ok()?;
    if !out.status.success() {
        return None;
    }
    serde_json::from_slice(&out.stdout).ok()
}

pub fn query_active_window() -> Option<ActiveWindow> {
    let val = query_json("activewindow")?;
    let address = val.get("address").and_then(Value::as_str).unwrap_or_default();
    if address.is_empty() {
        return None;
    }
    Some(ActiveWindow {
        address: address.to_string(),
        class: val.get("class").and_then(Value::as_str).unwrap_or_default().to_string(),
        title: val.get("title").and_then(Value::as_str).unwrap_or_default().to_string(),
        workspace_id: val
            .get("workspace")
            .and_then(|w| w.get("id"))
            .and_then(Value::as_i64)
            .unwrap_or(0),
        workspace_name: val
            .get("workspace")
            .and_then(|w| w.get("name"))
            .and_then(Value::as_str)
            .unwrap_or_default()
            .to_string(),
        xwayland: val.get("xwayland").and_then(Value::as_bool).unwrap_or(false),
        monitor: val.get("monitor").and_then(Value::as_i64).unwrap_or(0),
        pid: val.get("pid").and_then(Value::as_i64).unwrap_or(0),
    })
}

pub fn list_windows() -> Vec<WindowSummary> {
    let Some(val) = query_json("clients") else {
        return vec![];
    };
    let Some(arr) = val.as_array() else {
        return vec![];
    };
    let mut windows: Vec<WindowSummary> = arr
        .iter()
        .filter_map(|c| {
            let address = c.get("address").and_then(Value::as_str)?;
            if address.is_empty() {
                return None;
            }
            let at_arr = c.get("at").and_then(Value::as_array);
            let at = [
                at_arr.and_then(|a| a.first()).and_then(Value::as_i64).unwrap_or(0),
                at_arr.and_then(|a| a.get(1)).and_then(Value::as_i64).unwrap_or(0),
            ];
            let sz_arr = c.get("size").and_then(Value::as_array);
            let size = [
                sz_arr.and_then(|a| a.first()).and_then(Value::as_i64).unwrap_or(0),
                sz_arr.and_then(|a| a.get(1)).and_then(Value::as_i64).unwrap_or(0),
            ];
            Some(WindowSummary {
                address: address.to_string(),
                class: c.get("class").and_then(Value::as_str).unwrap_or_default().to_string(),
                title: c.get("title").and_then(Value::as_str).unwrap_or_default().to_string(),
                workspace_id: c
                    .get("workspace")
                    .and_then(|w| w.get("id"))
                    .and_then(Value::as_i64)
                    .unwrap_or(0),
                workspace_name: c
                    .get("workspace")
                    .and_then(|w| w.get("name"))
                    .and_then(Value::as_str)
                    .unwrap_or_default()
                    .to_string(),
                at,
                size,
                focus_history_id: c.get("focusHistoryID").and_then(Value::as_i64).unwrap_or(i64::MAX),
                xwayland: c.get("xwayland").and_then(Value::as_bool).unwrap_or(false),
            })
        })
        .collect();
    windows.sort_by_key(|w| w.focus_history_id);
    windows
}

/// Resolves a user/agent window query (e.g. `"brave"`, `"0x5587..."`, `"address:0x..."`, or title substring)
/// to a Hyprland Lua window selector.
pub fn resolve_window_selector(
    query: &str,
    windows: &[WindowSummary],
    active_workspace_id: Option<i64>,
) -> Option<String> {
    let trimmed = query.trim();
    if trimmed.is_empty() {
        return None;
    }
    if trimmed.starts_with("address:")
        || trimmed.starts_with("class:")
        || trimmed.starts_with("title:")
        || trimmed.starts_with("pid:")
    {
        return Some(trimmed.to_string());
    }
    if trimmed.starts_with("0x") {
        return Some(format!("address:{trimmed}"));
    }

    let needle = trimmed.to_ascii_lowercase();
    let best_match = |pred: &dyn Fn(&WindowSummary) -> bool| -> Option<&WindowSummary> {
        windows
            .iter()
            .filter(|w| pred(w))
            .min_by_key(|w| {
                let on_active_ws = active_workspace_id.is_some_and(|id| w.workspace_id == id);
                (!on_active_ws, w.focus_history_id)
            })
    };

    if let Some(w) = best_match(&|w| w.class.to_ascii_lowercase().contains(&needle)) {
        return Some(format!("address:{}", w.address));
    }
    if let Some(w) = best_match(&|w| w.title.to_ascii_lowercase().contains(&needle)) {
        return Some(format!("address:{}", w.address));
    }
    None
}

pub fn list_outputs() -> Vec<OutputSummary> {
    let Some(val) = query_json("monitors") else {
        return vec![];
    };
    let Some(arr) = val.as_array() else {
        return vec![];
    };
    arr.iter()
        .filter_map(|m| {
            Some(OutputSummary {
                name: m.get("name")?.as_str()?.to_string(),
                width: m.get("width")?.as_u64()? as u32,
                height: m.get("height")?.as_u64()? as u32,
                scale: m.get("scale").and_then(Value::as_f64).unwrap_or(1.0),
                focused: m.get("focused").and_then(Value::as_bool).unwrap_or(false),
            })
        })
        .collect()
}

pub fn focused_output_name() -> String {
    list_outputs()
        .into_iter()
        .find(|o| o.focused)
        .map(|o| o.name)
        .unwrap_or_else(|| "auto".into())
}

pub fn is_session_locked() -> bool {
    for bin in ["hyprlock", "swaylock", "gtklock"] {
        if let Ok(o) = Command::new("pgrep").args(["-x", bin]).output() {
            if o.status.success() && !o.stdout.is_empty() {
                return true;
            }
        }
    }
    false
}

pub fn atspi_is_enabled() -> Option<bool> {
    let out = Command::new("gdbus")
        .args([
            "call",
            "--session",
            "--dest",
            "org.a11y.Bus",
            "--object-path",
            "/org/a11y/bus",
            "--method",
            "org.freedesktop.DBus.Properties.Get",
            "org.a11y.Status",
            "IsEnabled",
        ])
        .output()
        .ok()?;
    if !out.status.success() {
        return None;
    }
    let s = String::from_utf8_lossy(&out.stdout);
    if s.contains("true") {
        Some(true)
    } else if s.contains("false") {
        Some(false)
    } else {
        None
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn sample_windows() -> Vec<WindowSummary> {
        vec![
            WindowSummary {
                address: "0xaaa".into(),
                class: "brave-browser".into(),
                title: "Gmail - Brave".into(),
                workspace_id: 2,
                workspace_name: "2".into(),
                focus_history_id: 0,
                ..Default::default()
            },
            WindowSummary {
                address: "0xbbb".into(),
                class: "brave-browser".into(),
                title: "Docs - Brave".into(),
                workspace_id: 1,
                workspace_name: "1".into(),
                focus_history_id: 2,
                ..Default::default()
            },
            WindowSummary {
                address: "0xccc".into(),
                class: "firefox".into(),
                title: "Mozilla Firefox".into(),
                workspace_id: 1,
                workspace_name: "1".into(),
                focus_history_id: 1,
                ..Default::default()
            },
        ]
    }

    #[test]
    fn resolve_window_selector_handles_prefixes_and_raw_address() {
        let wins = sample_windows();
        assert_eq!(resolve_window_selector("address:0x123", &wins, None).as_deref(), Some("address:0x123"));
        assert_eq!(resolve_window_selector("class:firefox", &wins, None).as_deref(), Some("class:firefox"));
        assert_eq!(resolve_window_selector("title:Docs", &wins, None).as_deref(), Some("title:Docs"));
        assert_eq!(resolve_window_selector("pid:42", &wins, None).as_deref(), Some("pid:42"));
        assert_eq!(resolve_window_selector("0xdeadbeef", &wins, None).as_deref(), Some("address:0xdeadbeef"));
        assert_eq!(resolve_window_selector("   ", &wins, None), None);
    }

    #[test]
    fn resolve_window_selector_prefers_class_active_workspace_and_focus_history() {
        let wins = sample_windows();
        // Without active workspace hint, lowest focus_history_id wins.
        assert_eq!(resolve_window_selector("brave", &wins, None).as_deref(), Some("address:0xaaa"));
        // With active workspace 1, prefer brave on workspace 1.
        assert_eq!(resolve_window_selector("brave", &wins, Some(1)).as_deref(), Some("address:0xbbb"));
        // Falls back to title match when class does not match.
        assert_eq!(resolve_window_selector("gmail", &wins, Some(1)).as_deref(), Some("address:0xaaa"));
        // Unknown window returns None.
        assert_eq!(resolve_window_selector("nonexistent-app", &wins, Some(1)), None);
    }
}
