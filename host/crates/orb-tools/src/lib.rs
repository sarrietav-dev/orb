//! Hyprland inspection, best-effort focus observation, and safe Wayland text injection.

pub mod focus;
pub mod hyprland;
pub mod input;

pub use focus::{classify_window, FocusObserver, FocusState};
pub use hyprland::{
    detect_instance_signature, is_session_locked, list_outputs, list_windows, query_active_window,
    query_json, resolve_hypr_env, resolve_window_selector, ActiveWindow, HyprEnv, WindowSummary,
};
pub use input::{
    inject_text, parse_key_chord, send_key_chord, validate_text_request, InputError, MAX_TEXT_BYTES,
};
