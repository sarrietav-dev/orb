use orb_protocol::OutputSummary;
use serde_json::Value;
use std::process::Command;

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
