pub mod discovery;
pub mod hypr;
pub mod mcp;

use std::path::PathBuf;

pub fn default_socket_path() -> PathBuf {
    let runtime = std::env::var("XDG_RUNTIME_DIR")
        .unwrap_or_else(|_| format!("/run/user/{}", unsafe { libc::geteuid() }));
    PathBuf::from(runtime).join("orb").join("orb.sock")
}
