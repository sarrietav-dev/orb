use crate::backends::{AcpBackend, ClaudeBackend, CodexBackend, OpenCodeBackend, PiBackend, ScriptedTestBackend};
use crate::AgentBackend;
use std::sync::Arc;

/// Selects the requested or discovered `AgentBackend` strategy.
/// `scripted-test` is strictly refused unless `allow_test_backend` is explicitly true.
pub fn select_backend(
    preferred: Option<&str>,
    allow_test_backend: bool,
) -> Option<Arc<dyn AgentBackend>> {
    if let Some(id) = preferred {
        match id {
            "scripted-test" if allow_test_backend => return Some(Arc::new(ScriptedTestBackend)),
            "claude" => return Some(Arc::new(ClaudeBackend)),
            "opencode" => return Some(Arc::new(OpenCodeBackend)),
            "copilot" => {
                return Some(Arc::new(AcpBackend {
                    id_name: "copilot",
                    binary: "copilot",
                    args: &["--acp"],
                }))
            }
            "agy" => {
                return Some(Arc::new(AcpBackend {
                    id_name: "agy",
                    binary: "agy",
                    args: &["acp"],
                }))
            }
            "omp" => {
                return Some(Arc::new(AcpBackend {
                    id_name: "omp",
                    binary: "omp",
                    args: &["--mode=acp"],
                }))
            }
            "pi" | "local" => return Some(Arc::new(PiBackend)),
            "codex" => return Some(Arc::new(CodexBackend)),
            _ => return None,
        }
    }
    Some(Arc::new(ClaudeBackend))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn scripted_test_backend_is_refused_by_default() {
        assert!(select_backend(Some("scripted-test"), false).is_none());
        assert_eq!(select_backend(Some("scripted-test"), true).unwrap().id(), "scripted-test");
        assert_eq!(select_backend(Some("claude"), false).unwrap().id(), "claude");
        assert_eq!(select_backend(Some("opencode"), false).unwrap().id(), "opencode");
        assert_eq!(select_backend(Some("copilot"), false).unwrap().id(), "copilot");
        assert_eq!(select_backend(Some("pi"), false).unwrap().id(), "pi");
        assert_eq!(select_backend(Some("codex"), false).unwrap().id(), "codex");
        assert_eq!(select_backend(None, false).unwrap().id(), "claude");
    }
}
