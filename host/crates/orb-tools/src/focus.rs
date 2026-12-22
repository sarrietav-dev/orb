use crate::hyprland::{atspi_is_enabled, focused_output_name, query_active_window, ActiveWindow};
use serde::{Deserialize, Serialize};
use std::process::Command;

/// Normalized focus snapshot sent to Android via `focus.get` and `focus.changed`.
/// Never contains password text or text-field contents.
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct FocusState {
    pub epoch: u64,
    /// One of `"editable"`, `"noneditable"`, or `"unknown"`.
    pub state: String,
    pub sensitive: bool,
    pub app_id: String,
    pub window_id: String,
    pub window_title: String,
    pub output_id: String,
    pub xwayland: bool,
}

impl Default for FocusState {
    fn default() -> Self {
        Self {
            epoch: 0,
            state: "unknown".into(),
            sensitive: false,
            app_id: String::new(),
            window_id: String::new(),
            window_title: String::new(),
            output_id: "auto".into(),
            xwayland: false,
        }
    }
}

const TERMINAL_CLASSES: &[&str] = &[
    "foot",
    "footclient",
    "kitty",
    "alacritty",
    "ghostty",
    "com.mitchellh.ghostty",
    "wezterm",
    "org.wezfurlong.wezterm",
    "xterm",
    "gnome-terminal",
    "konsole",
    "org.omarchy.herdr",
];

const SENSITIVE_CLASSES: &[&str] = &[
    "polkit",
    "pinentry",
    "hyprpolkitagent",
    "gcr-prompter",
    "1password",
    "bitwarden",
    "keepassxc",
    "ssh-askpass",
    "kwallet",
];

/// Classifies a window purely from metadata + optional AT-SPI role.
/// Per Orb spec, terminals and Neovim ALWAYS classify as `"unknown"` so the soft
/// keyboard never auto-pops when clicking inside a terminal emulator.
pub fn classify_window(app_id: &str, title: &str, atspi_role: Option<&str>) -> (&'static str, bool) {
    let app_lower = app_id.to_ascii_lowercase();
    let title_lower = title.to_ascii_lowercase();

    let is_sensitive_window = SENSITIVE_CLASSES.iter().any(|c| app_lower.contains(c))
        || title_lower.contains("authentication required")
        || title_lower.contains("enter password");

    if let Some(role_raw) = atspi_role {
        let role = role_raw.to_ascii_lowercase();
        if role.contains("password") {
            return ("editable", true);
        }
        if matches!(
            role.as_str(),
            "text" | "entry" | "search entry" | "search-entry" | "combo box" | "combo-box"
        ) {
            return ("editable", is_sensitive_window);
        }
        if matches!(
            role.as_str(),
            "push button" | "button" | "label" | "image" | "frame" | "panel" | "menu item"
        ) {
            return ("noneditable", is_sensitive_window);
        }
    }

    if is_sensitive_window {
        return ("unknown", true);
    }

    if TERMINAL_CLASSES.iter().any(|t| app_lower == *t || app_lower.contains(t))
        || title_lower.contains("nvim")
        || title_lower.contains("neovim")
    {
        return ("unknown", false);
    }

    ("unknown", false)
}

/// Best-effort query of focused AT-SPI2 accessible role via python3 `gi`/`Atspi`
/// when `org.a11y.Status.IsEnabled` is true. Never reads text contents or passwords.
fn query_atspi_focused_role() -> Option<String> {
    if atspi_is_enabled() != Some(true) {
        return None;
    }
    let script = r#"
import sys
try:
    import gi
    gi.require_version('Atspi', '2.0')
    from gi.repository import Atspi
    desktop = Atspi.get_desktop(0)
    for i in range(desktop.get_child_count()):
        app = desktop.get_child_at_index(i)
        if not app:
            continue
        for j in range(app.get_child_count()):
            win = app.get_child_at_index(j)
            if not win:
                continue
            st = win.get_state_set()
            if not st or not st.contains(Atspi.StateType.ACTIVE):
                continue
            # DFS limited depth/count to avoid blocking
            stack = [win]
            visited = 0
            while stack and visited < 200:
                node = stack.pop()
                visited += 1
                nst = node.get_state_set()
                if nst and nst.contains(Atspi.StateType.FOCUSED):
                    print(node.get_role_name())
                    sys.exit(0)
                cnt = min(node.get_child_count(), 64)
                for k in range(cnt):
                    ch = node.get_child_at_index(k)
                    if ch:
                        stack.append(ch)
except Exception:
    pass
"#;
    let out = Command::new("python3").args(["-c", script]).output().ok()?;
    if !out.status.success() {
        return None;
    }
    let role = String::from_utf8_lossy(&out.stdout).trim().to_string();
    if role.is_empty() {
        None
    } else {
        Some(role)
    }
}

pub struct FocusObserver {
    current: FocusState,
}

impl Default for FocusObserver {
    fn default() -> Self {
        Self::new()
    }
}

impl FocusObserver {
    pub fn new() -> Self {
        Self {
            current: FocusState::default(),
        }
    }

    pub fn current(&self) -> &FocusState {
        &self.current
    }

    /// Refreshes focus from Hyprland (+ optional AT-SPI role). Returns `Some(new_state)`
    /// with an incremented monotonic `epoch` if focus changed.
    pub fn poll(&mut self) -> Option<FocusState> {
        let win = query_active_window();
        let output_id = focused_output_name();
        let role = win.as_ref().and_then(|_| {
            // Skip AT-SPI walk for known terminals (never auto-IME).
            let cls = win.as_ref().map(|w| w.class.to_ascii_lowercase()).unwrap_or_default();
            if TERMINAL_CLASSES.iter().any(|t| cls == *t || cls.contains(t)) {
                None
            } else {
                query_atspi_focused_role()
            }
        });
        self.apply_snapshot(win.as_ref(), &output_id, role.as_deref())
    }

    /// Pure state transition helper (easy to unit test without Hyprland/AT-SPI).
    pub fn apply_snapshot(
        &mut self,
        win: Option<&ActiveWindow>,
        output_id: &str,
        atspi_role: Option<&str>,
    ) -> Option<FocusState> {
        let (window_id, app_id, window_title, xwayland) = match win {
            Some(w) => (w.address.clone(), w.class.clone(), w.title.clone(), w.xwayland),
            None => (String::new(), String::new(), String::new(), false),
        };
        let (state_str, sensitive) = classify_window(&app_id, &window_title, atspi_role);
        let changed = self.current.window_id != window_id
            || self.current.app_id != app_id
            || self.current.state != state_str
            || self.current.sensitive != sensitive
            || self.current.xwayland != xwayland
            || self.current.output_id != output_id;

        if !changed && self.current.epoch > 0 {
            return None;
        }
        self.current = FocusState {
            epoch: self.current.epoch + 1,
            state: state_str.into(),
            sensitive,
            app_id,
            window_id,
            window_title,
            output_id: output_id.into(),
            xwayland,
        };
        Some(self.current.clone())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn terminals_always_classify_as_unknown() {
        assert_eq!(classify_window("foot", "sebas@omarchy:~", None), ("unknown", false));
        assert_eq!(classify_window("kitty", "nvim main.rs", None), ("unknown", false));
        assert_eq!(classify_window("com.mitchellh.ghostty", "shell", None), ("unknown", false));
        assert_eq!(classify_window("org.omarchy.herdr", "omarchy", None), ("unknown", false));
    }

    #[test]
    fn sensitive_windows_and_password_role_flag_sensitive() {
        assert_eq!(
            classify_window("gtk3-demo", "Login", Some("password text")),
            ("editable", true)
        );
        assert_eq!(
            classify_window("pinentry-gnome3", "Enter Password", None),
            ("unknown", true)
        );
        assert_eq!(
            classify_window("org.gnome.polkit", "Authentication Required", None),
            ("unknown", true)
        );
    }

    #[test]
    fn atspi_text_and_noneditable_roles_classify_cleanly() {
        assert_eq!(
            classify_window("org.gnome.Nautilus", "Home", Some("text")),
            ("editable", false)
        );
        assert_eq!(
            classify_window("org.gnome.Nautilus", "Home", Some("entry")),
            ("editable", false)
        );
        assert_eq!(
            classify_window("org.gnome.Nautilus", "Home", Some("push button")),
            ("noneditable", false)
        );
    }

    #[test]
    fn observer_increments_epoch_only_on_change() {
        let mut obs = FocusObserver::new();
        let w1 = ActiveWindow {
            address: "0x1".into(),
            class: "foot".into(),
            title: "shell".into(),
            xwayland: false,
            ..Default::default()
        };
        let s1 = obs.apply_snapshot(Some(&w1), "HDMI-A-1", None).unwrap();
        assert_eq!(s1.epoch, 1);
        assert_eq!(s1.state, "unknown");
        // Identical snapshot does not bump epoch
        assert!(obs.apply_snapshot(Some(&w1), "HDMI-A-1", None).is_none());

        let w2 = ActiveWindow {
            address: "0x2".into(),
            class: "gtk-test".into(),
            title: "Entry".into(),
            xwayland: false,
            ..Default::default()
        };
        let s2 = obs.apply_snapshot(Some(&w2), "HDMI-A-1", Some("entry")).unwrap();
        assert_eq!(s2.epoch, 2);
        assert_eq!(s2.state, "editable");
    }
}
