use crate::focus::FocusState;
use crate::hyprland::resolve_hypr_env;
use std::process::{Command, Stdio};
use thiserror::Error;

pub const MAX_TEXT_BYTES: usize = 4096;

#[derive(Debug, Error, PartialEq, Eq)]
pub enum InputError {
    #[error("host session is locked")]
    HostLocked,
    #[error("focus_epoch_mismatch: expected {expected}, current {current}")]
    FocusEpochMismatch { expected: u64, current: u64 },
    #[error("text payload is empty")]
    EmptyText,
    #[error("text payload exceeds {MAX_TEXT_BYTES} bytes")]
    TextTooLarge,
    #[error("xwayland_non_ascii_unsupported: refusing to send non-ASCII via wtype to XWayland window '{app_id}'")]
    XWaylandNonAsciiUnsupported { app_id: String },
    #[error("invalid key chord: {0}")]
    InvalidKeyChord(String),
    #[error("wtype failed: {0}")]
    WtypeFailed(String),
}

impl InputError {
    pub fn code(&self) -> &'static str {
        match self {
            InputError::HostLocked => "host_locked",
            InputError::FocusEpochMismatch { .. } => "stale_focus",
            InputError::EmptyText => "invalid_params",
            InputError::TextTooLarge => "invalid_params",
            InputError::XWaylandNonAsciiUnsupported { .. } => "xwayland_non_ascii_unsupported",
            InputError::InvalidKeyChord(_) => "invalid_params",
            InputError::WtypeFailed(_) => "input_failed",
        }
    }
}

/// Validates text injection preconditions without spawning any process.
pub fn validate_text_request(
    text: &str,
    expected_focus_epoch: Option<u64>,
    current_focus: &FocusState,
    locked: bool,
) -> Result<(), InputError> {
    if locked {
        return Err(InputError::HostLocked);
    }
    if let Some(expected) = expected_focus_epoch {
        if expected != current_focus.epoch {
            return Err(InputError::FocusEpochMismatch {
                expected,
                current: current_focus.epoch,
            });
        }
    }
    if text.is_empty() {
        return Err(InputError::EmptyText);
    }
    if text.len() > MAX_TEXT_BYTES {
        return Err(InputError::TextTooLarge);
    }
    // Phase 0 empirical finding (ADR-005): wtype corrupts non-ASCII Unicode on XWayland
    // (`hola ñ á...` -> `1234546474849404-4=`). Never silently corrupt user input.
    if current_focus.xwayland && !text.is_ascii() {
        return Err(InputError::XWaylandNonAsciiUnsupported {
            app_id: current_focus.app_id.clone(),
        });
    }
    Ok(())
}

/// Injects UTF-8 text into the focused Wayland window via `wtype -- <text>` (no shell).
pub fn inject_text(
    text: &str,
    expected_focus_epoch: Option<u64>,
    current_focus: &FocusState,
    locked: bool,
) -> Result<(), InputError> {
    validate_text_request(text, expected_focus_epoch, current_focus, locked)?;

    let env = resolve_hypr_env();
    let out = Command::new("wtype")
        .arg("--")
        .arg(text)
        .env("XDG_RUNTIME_DIR", &env.xdg_runtime_dir)
        .env("WAYLAND_DISPLAY", &env.wayland_display)
        .stdin(Stdio::null())
        .output()
        .map_err(|e| InputError::WtypeFailed(e.to_string()))?;

    if !out.status.success() {
        let stderr = String::from_utf8_lossy(&out.stderr).trim().to_string();
        return Err(InputError::WtypeFailed(if stderr.is_empty() {
            format!("exit {}", out.status)
        } else {
            stderr
        }));
    }
    Ok(())
}

/// Parses a chord string (e.g. `"Ctrl+L"`, `"Ctrl+Shift+T"`, `"Enter"`) into
/// `(wtype_modifiers, xkbcommon_keysym)`.
pub fn parse_key_chord(chord: &str) -> Result<(Vec<&'static str>, String), InputError> {
    let trimmed = chord.trim();
    if trimmed.is_empty() {
        return Err(InputError::InvalidKeyChord("empty chord".into()));
    }
    let parts: Vec<&str> = trimmed
        .split('+')
        .map(str::trim)
        .filter(|p| !p.is_empty())
        .collect();
    if parts.is_empty() {
        return Err(InputError::InvalidKeyChord(chord.into()));
    }

    let mut mods = Vec::with_capacity(parts.len().saturating_sub(1));
    for m in &parts[..parts.len() - 1] {
        let mapped = match m.to_ascii_lowercase().as_str() {
            "ctrl" | "control" => "ctrl",
            "shift" => "shift",
            "alt" | "mod1" => "alt",
            "altgr" => "altgr",
            "super" | "meta" | "win" | "logo" | "mod4" => "logo",
            other => {
                return Err(InputError::InvalidKeyChord(format!(
                    "unknown modifier '{other}' in '{chord}'"
                )));
            }
        };
        if !mods.contains(&mapped) {
            mods.push(mapped);
        }
    }

    let raw_key = parts[parts.len() - 1];
    let key_l = raw_key.to_ascii_lowercase();
    let keysym = match key_l.as_str() {
        "enter" | "return" => "Return".to_string(),
        "esc" | "escape" => "Escape".to_string(),
        "tab" => "Tab".to_string(),
        "backspace" | "bksp" => "BackSpace".to_string(),
        "delete" | "del" => "Delete".to_string(),
        "space" => "space".to_string(),
        "up" => "Up".to_string(),
        "down" => "Down".to_string(),
        "left" => "Left".to_string(),
        "right" => "Right".to_string(),
        "home" => "Home".to_string(),
        "end" => "End".to_string(),
        "pageup" | "pgup" => "Prior".to_string(),
        "pagedown" | "pgdn" => "Next".to_string(),
        "insert" | "ins" => "Insert".to_string(),
        "f1" | "f2" | "f3" | "f4" | "f5" | "f6" | "f7" | "f8" | "f9" | "f10" | "f11" | "f12" => {
            key_l.to_ascii_uppercase()
        }
        "/" => "slash".to_string(),
        "." => "period".to_string(),
        "," => "comma".to_string(),
        "-" => "minus".to_string(),
        "=" => "equal".to_string(),
        "[" => "bracketleft".to_string(),
        "]" => "bracketright".to_string(),
        s if s.len() == 1 && s.bytes().all(|b| b.is_ascii_alphanumeric()) => s.to_string(),
        other => {
            return Err(InputError::InvalidKeyChord(format!(
                "unsupported key '{other}' in '{chord}'"
            )));
        }
    };

    Ok((mods, keysym))
}

/// Sends a keyboard chord via `wtype` with explicit argument array (no shell).
pub fn send_key_chord(chord: &str, locked: bool) -> Result<(Vec<&'static str>, String), InputError> {
    if locked {
        return Err(InputError::HostLocked);
    }
    let (mods, key) = parse_key_chord(chord)?;
    let env = resolve_hypr_env();

    let mut cmd = Command::new("wtype");
    for m in &mods {
        cmd.arg("-M").arg(m);
    }
    cmd.arg("-k").arg(&key);
    for m in mods.iter().rev() {
        cmd.arg("-m").arg(m);
    }

    let out = cmd
        .env("XDG_RUNTIME_DIR", &env.xdg_runtime_dir)
        .env("WAYLAND_DISPLAY", &env.wayland_display)
        .stdin(Stdio::null())
        .output()
        .map_err(|e| InputError::WtypeFailed(e.to_string()))?;

    if !out.status.success() {
        let stderr = String::from_utf8_lossy(&out.stderr).trim().to_string();
        return Err(InputError::WtypeFailed(if stderr.is_empty() {
            format!("exit {}", out.status)
        } else {
            stderr
        }));
    }
    Ok((mods, key))
}

#[cfg(test)]
mod tests {
    use super::*;

    fn wayland_focus(epoch: u64) -> FocusState {
        FocusState {
            epoch,
            state: "editable".into(),
            sensitive: false,
            app_id: "gtk-entry".into(),
            window_id: "0x1".into(),
            window_title: "Test".into(),
            output_id: "HDMI-A-1".into(),
            xwayland: false,
        }
    }

    #[test]
    fn rejects_when_locked() {
        let err = validate_text_request("hola", Some(1), &wayland_focus(1), true).unwrap_err();
        assert_eq!(err, InputError::HostLocked);
        assert_eq!(err.code(), "host_locked");
    }

    #[test]
    fn rejects_focus_epoch_mismatch() {
        let err = validate_text_request("hola", Some(1), &wayland_focus(2), false).unwrap_err();
        assert_eq!(
            err,
            InputError::FocusEpochMismatch {
                expected: 1,
                current: 2
            }
        );
        assert_eq!(err.code(), "stale_focus");
    }

    #[test]
    fn rejects_non_ascii_on_xwayland_but_allows_ascii_and_wayland_unicode() {
        let mut xw = wayland_focus(3);
        xw.xwayland = true;
        xw.app_id = "legacy-x11".into();

        assert!(validate_text_request("hello", Some(3), &xw, false).is_ok());
        let err = validate_text_request("hola ñ á", Some(3), &xw, false).unwrap_err();
        assert_eq!(err.code(), "xwayland_non_ascii_unsupported");

        assert!(validate_text_request("hola ñ á é í ó ú ¿¡", Some(3), &wayland_focus(3), false).is_ok());
    }

    #[test]
    fn rejects_empty_and_oversized_text() {
        assert_eq!(
            validate_text_request("", None, &wayland_focus(1), false).unwrap_err(),
            InputError::EmptyText
        );
        let big = "a".repeat(MAX_TEXT_BYTES + 1);
        assert_eq!(
            validate_text_request(&big, None, &wayland_focus(1), false).unwrap_err(),
            InputError::TextTooLarge
        );
    }

    #[test]
    fn parses_valid_and_rejects_invalid_key_chords() {
        assert_eq!(parse_key_chord("Ctrl+L").unwrap(), (vec!["ctrl"], "l".into()));
        assert_eq!(parse_key_chord("Enter").unwrap(), (vec![], "Return".into()));
        assert_eq!(parse_key_chord("Ctrl+Shift+T").unwrap(), (vec!["ctrl", "shift"], "t".into()));
        assert_eq!(parse_key_chord("Alt+Left").unwrap(), (vec!["alt"], "Left".into()));
        assert_eq!(parse_key_chord("Super+Q").unwrap(), (vec!["logo"], "q".into()));
        assert_eq!(parse_key_chord("F5").unwrap(), (vec![], "F5".into()));
        assert_eq!(parse_key_chord("Ctrl+/").unwrap(), (vec!["ctrl"], "slash".into()));

        assert_eq!(parse_key_chord("").unwrap_err().code(), "invalid_params");
        assert_eq!(parse_key_chord("Hyper+X").unwrap_err().code(), "invalid_params");
        assert_eq!(parse_key_chord("Ctrl+UnknownKey").unwrap_err().code(), "invalid_params");
    }
}
