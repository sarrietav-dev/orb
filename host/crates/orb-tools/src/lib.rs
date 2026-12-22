//! Hyprland inspection, best-effort focus observation, and safe Wayland text injection.

pub mod focus;
pub mod hyprland;
pub mod input;

pub use focus::{classify_window, FocusObserver, FocusState};
pub use hyprland::{
    detect_instance_signature, is_session_locked, list_outputs, query_active_window, query_json,
    resolve_hypr_env, ActiveWindow, HyprEnv,
};
pub use input::{inject_text, validate_text_request, InputError, MAX_TEXT_BYTES};
