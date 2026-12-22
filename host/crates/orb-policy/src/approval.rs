use serde::{Deserialize, Serialize};
use serde_json::Value;
use std::collections::HashMap;
use std::time::{SystemTime, UNIX_EPOCH};
use thiserror::Error;
use url::Url;
use uuid::Uuid;

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum RiskDecision {
    Allow,
    Ask,
    Deny,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum ApprovalDecision {
    ApproveOnce,
    Deny,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum ApprovalStatus {
    Pending,
    Approved,
    Denied,
    Expired,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ApprovalTicket {
    pub action_id: String,
    pub task_id: String,
    pub device_id: String,
    pub tool: String,
    pub summary: String,
    pub target: String,
    pub effect: String,
    pub created_at_ms: u64,
    pub expires_at_ms: u64,
    pub status: ApprovalStatus,
}

#[derive(Debug, Error, PartialEq, Eq)]
pub enum ApprovalError {
    #[error("unknown approval action_id")]
    NotFound,
    #[error("approval ticket does not belong to this task")]
    WrongTask,
    #[error("approval ticket does not belong to this device")]
    WrongDevice,
    #[error("approval ticket expired")]
    Expired,
    #[error("approval ticket already consumed")]
    AlreadyConsumed,
}

impl ApprovalError {
    pub fn code(&self) -> &'static str {
        match self {
            ApprovalError::NotFound => "not_found",
            ApprovalError::WrongTask | ApprovalError::WrongDevice => "unauthorized",
            ApprovalError::Expired => "approval_expired",
            ApprovalError::AlreadyConsumed => "conflict",
        }
    }
}

pub fn now_ms() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as u64)
        .unwrap_or(0)
}

const READ_ONLY_TOOLS: &[&str] = &[
    "desktop_state",
    "screenshot",
    "accessible_ui",
    "focused_editable",
    "verify_state",
    "report_progress",
];

const DENIED_TOOLS: &[&str] = &[
    "shell",
    "bash",
    "exec_raw",
    "clipboard_read",
    "clipboard_write",
    "read_password",
    "read_ssh_key",
];

const DANGEROUS_CHORDS: &[&str] = &[
    "ctrl+alt+del",
    "ctrl+alt+delete",
    "super+q",
    "super+shift+e",
    "alt+f4",
];

const SENSITIVE_TEXT_PATTERNS: &[&str] = &[
    "rm -rf",
    "sudo ",
    "systemctl disable",
    "shutdown",
    "reboot",
    "mkfs",
    "dd if=",
];

/// A plain http(s) URL without whitespace, login details or shell characters in the host.
pub fn is_safe_web_url(raw: &str) -> bool {
    if !(raw.starts_with("http://") || raw.starts_with("https://"))
        || raw.chars().any(|c| c.is_whitespace() || c.is_control())
        || raw.contains('`')
        || raw.contains("$(")
    {
        return false;
    }
    let Ok(url) = Url::parse(raw) else {
        return false;
    };
    url.username().is_empty()
        && url.password().is_none()
        && url.host_str().is_some_and(|h| {
            !h.is_empty() && h.chars().all(|c| c.is_ascii_alphanumeric() || ".-:[]_".contains(c))
        })
}

/// Evaluates Orb's deterministic host-side risk policy before any MCP tool executes.
pub fn classify_action(
    tool: &str,
    args: &Value,
    sensitive_focus: bool,
    risk_hint: Option<&str>,
) -> RiskDecision {
    let tool_l = tool.to_ascii_lowercase();
    if DENIED_TOOLS.contains(&tool_l.as_str()) {
        return RiskDecision::Deny;
    }
    if READ_ONLY_TOOLS.contains(&tool_l.as_str()) {
        return RiskDecision::Allow;
    }
    if matches!(risk_hint, Some("ask")) {
        return RiskDecision::Ask;
    }
    if matches!(risk_hint, Some("deny")) {
        return RiskDecision::Deny;
    }
    if tool_l == "type_text" {
        if sensitive_focus {
            return RiskDecision::Ask;
        }
        let text = args
            .get("text")
            .and_then(Value::as_str)
            .unwrap_or_default()
            .to_ascii_lowercase();
        if SENSITIVE_TEXT_PATTERNS.iter().any(|p| text.contains(p)) {
            return RiskDecision::Ask;
        }
    }
    if tool_l == "key_chord" {
        let chord = args
            .get("chord")
            .and_then(Value::as_str)
            .unwrap_or_default()
            .to_ascii_lowercase();
        if DANGEROUS_CHORDS.iter().any(|c| chord == *c) {
            return RiskDecision::Ask;
        }
    }
    if tool_l == "open_app" {
        let app = args
            .get("app")
            .and_then(Value::as_str)
            .unwrap_or_default();
        // Reject obvious shell metacharacters outright.
        if app.contains(';') || app.contains('|') || app.contains('&') || app.contains('`') || app.contains("$(") {
            return RiskDecision::Deny;
        }
    }
    if tool_l == "open_url" {
        let url = args
            .get("url")
            .and_then(Value::as_str)
            .unwrap_or_default();
        if !is_safe_web_url(url) {
            return RiskDecision::Deny;
        }
    }
    RiskDecision::Allow
}

pub struct ApprovalManager {
    tickets: HashMap<String, ApprovalTicket>,
}

impl Default for ApprovalManager {
    fn default() -> Self {
        Self::new()
    }
}

impl ApprovalManager {
    pub fn new() -> Self {
        Self {
            tickets: HashMap::new(),
        }
    }

    #[allow(clippy::too_many_arguments)]
    pub fn create_ticket(
        &mut self,
        task_id: impl Into<String>,
        device_id: impl Into<String>,
        tool: impl Into<String>,
        summary: impl Into<String>,
        target: impl Into<String>,
        effect: impl Into<String>,
        ttl_ms: u64,
        created_at_ms: u64,
    ) -> ApprovalTicket {
        let ticket = ApprovalTicket {
            action_id: format!("act-{}", Uuid::new_v4().simple()),
            task_id: task_id.into(),
            device_id: device_id.into(),
            tool: tool.into(),
            summary: summary.into(),
            target: target.into(),
            effect: effect.into(),
            created_at_ms,
            expires_at_ms: created_at_ms.saturating_add(ttl_ms),
            status: ApprovalStatus::Pending,
        };
        self.tickets.insert(ticket.action_id.clone(), ticket.clone());
        ticket
    }

    pub fn respond(
        &mut self,
        action_id: &str,
        task_id: &str,
        device_id: &str,
        decision: ApprovalDecision,
        at_ms: u64,
    ) -> Result<ApprovalTicket, ApprovalError> {
        let ticket = self
            .tickets
            .get_mut(action_id)
            .ok_or(ApprovalError::NotFound)?;

        if ticket.status != ApprovalStatus::Pending {
            return Err(ApprovalError::AlreadyConsumed);
        }
        if ticket.task_id != task_id {
            return Err(ApprovalError::WrongTask);
        }
        if ticket.device_id != device_id {
            return Err(ApprovalError::WrongDevice);
        }
        if at_ms > ticket.expires_at_ms {
            ticket.status = ApprovalStatus::Expired;
            return Err(ApprovalError::Expired);
        }
        ticket.status = match decision {
            ApprovalDecision::ApproveOnce => ApprovalStatus::Approved,
            ApprovalDecision::Deny => ApprovalStatus::Denied,
        };
        Ok(ticket.clone())
    }

    pub fn cancel_for_task(&mut self, task_id: &str) {
        for t in self.tickets.values_mut() {
            if t.task_id == task_id && t.status == ApprovalStatus::Pending {
                t.status = ApprovalStatus::Denied;
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    #[test]
    fn classifies_allow_ask_and_deny_rules() {
        assert_eq!(classify_action("desktop_state", &json!({}), false, None), RiskDecision::Allow);
        assert_eq!(classify_action("click", &json!({"x":10,"y":20}), false, None), RiskDecision::Allow);
        assert_eq!(classify_action("type_text", &json!({"text":"hello"}), true, None), RiskDecision::Ask);
        assert_eq!(classify_action("type_text", &json!({"text":"sudo rm -rf /"}), false, None), RiskDecision::Ask);
        assert_eq!(classify_action("key_chord", &json!({"chord":"Super+Q"}), false, None), RiskDecision::Ask);
        assert_eq!(classify_action("click", &json!({}), false, Some("ask")), RiskDecision::Ask);
        assert_eq!(classify_action("shell", &json!({}), false, None), RiskDecision::Deny);
        assert_eq!(classify_action("clipboard_read", &json!({}), false, None), RiskDecision::Deny);
        assert_eq!(classify_action("open_app", &json!({"app":"foot; id"}), false, None), RiskDecision::Deny);
        assert_eq!(classify_action("open_url", &json!({"url":"https://google.com"}), false, None), RiskDecision::Allow);
        assert_eq!(classify_action("open_url", &json!({"url":"file:///etc/passwd"}), false, None), RiskDecision::Deny);
        assert_eq!(classify_action("open_url", &json!({"url":"javascript:alert(1)"}), false, None), RiskDecision::Deny);
        assert_eq!(classify_action("open_url", &json!({"url":"https://example.com;id"}), false, None), RiskDecision::Deny);
    }

    #[test]
    fn open_url_allows_query_params_and_denies_bad_hosts() {
        let open = |url: &str| classify_action("open_url", &json!({ "url": url }), false, None);
        for url in [
            "https://www.google.com/search?q=orb&hl=en",
            "https://example.com/a;b?x=1|2",
            "http://localhost:3000/?a=1&b=2",
            "http://[::1]:8080/",
        ] {
            assert_eq!(open(url), RiskDecision::Allow, "{url}");
        }
        for url in [
            "https://example.com;id",
            "https://a.com&b",
            "https://user:pw@example.com/",
            "https://good.com@evil.com/",
            "https://",
            "https://a.com/ b",
            "https://a.com/$(id)",
            "https://a.com/`id`",
            "file:///etc/passwd",
        ] {
            assert_eq!(open(url), RiskDecision::Deny, "{url}");
        }
    }

    #[test]
    fn approval_ticket_enforces_binding_expiry_and_single_use() {
        let mut mgr = ApprovalManager::new();
        let t = mgr.create_ticket("task-1", "phone-a", "type_text", "Type sudo command", "foot", "Runs elevated command", 5_000, 1_000);

        // Wrong device rejected
        assert_eq!(
            mgr.respond(&t.action_id, "task-1", "phone-b", ApprovalDecision::ApproveOnce, 2_000).unwrap_err(),
            ApprovalError::WrongDevice
        );
        // Wrong task rejected
        assert_eq!(
            mgr.respond(&t.action_id, "task-2", "phone-a", ApprovalDecision::ApproveOnce, 2_000).unwrap_err(),
            ApprovalError::WrongTask
        );
        // Valid approval succeeds once
        let ok = mgr.respond(&t.action_id, "task-1", "phone-a", ApprovalDecision::ApproveOnce, 2_000).unwrap();
        assert_eq!(ok.status, ApprovalStatus::Approved);
        // Replay rejected
        assert_eq!(
            mgr.respond(&t.action_id, "task-1", "phone-a", ApprovalDecision::ApproveOnce, 2_100).unwrap_err(),
            ApprovalError::AlreadyConsumed
        );

        // Expired ticket rejected
        let t2 = mgr.create_ticket("task-1", "phone-a", "key_chord", "Close window", "app", "Closes app", 1_000, 1_000);
        assert_eq!(
            mgr.respond(&t2.action_id, "task-1", "phone-a", ApprovalDecision::ApproveOnce, 2_500).unwrap_err(),
            ApprovalError::Expired
        );
    }
}
