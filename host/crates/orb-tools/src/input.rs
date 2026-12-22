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
}
