use orb_protocol::{LeaseOwner, LeaseState};
use serde::{Deserialize, Serialize};
use thiserror::Error;

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub enum LeaseMode {
    Idle,
    UserControl,
    AgentControl {
        task_id: String,
        generation: u64,
        paused: bool,
        pause_reason: Option<String>,
    },
}

#[derive(Debug, Error, PartialEq, Eq)]
pub enum LeaseError {
    #[error("host session is locked")]
    HostLocked,
    #[error("no active agent lease")]
    NoAgentLease,
    #[error("agent lease is paused ({0})")]
    LeasePaused(String),
    #[error("lease task mismatch: expected {expected}, got {got}")]
    TaskMismatch { expected: String, got: String },
    #[error("stale lease generation: expected {expected}, got {got}")]
    StaleGeneration { expected: u64, got: u64 },
}

impl LeaseError {
    pub fn code(&self) -> &'static str {
        match self {
            LeaseError::HostLocked => "host_locked",
            LeaseError::NoAgentLease => "lease_revoked",
            LeaseError::LeasePaused(_) => "lease_paused",
            LeaseError::TaskMismatch { .. } => "lease_revoked",
            LeaseError::StaleGeneration { .. } => "stale_lease",
        }
    }
}

/// Single authoritative desktop input lease with monotonic generation gating.
pub struct LeaseManager {
    generation: u64,
    mode: LeaseMode,
}

impl Default for LeaseManager {
    fn default() -> Self {
        Self::new()
    }
}

impl LeaseManager {
    pub fn new() -> Self {
        Self {
            generation: 0,
            mode: LeaseMode::Idle,
        }
    }

    pub fn generation(&self) -> u64 {
        self.generation
    }

    pub fn mode(&self) -> &LeaseMode {
        &self.mode
    }

    pub fn active_task_id(&self) -> Option<&str> {
        match &self.mode {
            LeaseMode::AgentControl { task_id, .. } => Some(task_id.as_str()),
            _ => None,
        }
    }

    pub fn to_protocol_state(&self) -> LeaseState {
        match &self.mode {
            LeaseMode::Idle => LeaseState {
                owner: LeaseOwner::None,
                generation: self.generation,
                task_id: None,
            },
            LeaseMode::UserControl => LeaseState {
                owner: LeaseOwner::User,
                generation: self.generation,
                task_id: None,
            },
            LeaseMode::AgentControl { task_id, paused, .. } => LeaseState {
                owner: if *paused {
                    LeaseOwner::User
                } else {
                    LeaseOwner::Agent
                },
                generation: self.generation,
                task_id: Some(task_id.clone()),
            },
        }
    }

    /// Grants a new agent lease for `task_id`, bumping the monotonic generation.
    pub fn acquire_agent(&mut self, task_id: impl Into<String>) -> u64 {
        self.generation += 1;
        let gen = self.generation;
        self.mode = LeaseMode::AgentControl {
            task_id: task_id.into(),
            generation: gen,
            paused: false,
            pause_reason: None,
        };
        gen
    }

    /// Validates that `(task_id, generation)` currently holds an active, unpaused lease.
    pub fn validate_agent_action(
        &self,
        task_id: &str,
        generation: u64,
        host_locked: bool,
    ) -> Result<(), LeaseError> {
        if host_locked {
            return Err(LeaseError::HostLocked);
        }
        match &self.mode {
            LeaseMode::AgentControl {
                task_id: active_task,
                generation: active_gen,
                paused,
                pause_reason,
            } => {
                if active_task != task_id {
                    return Err(LeaseError::TaskMismatch {
                        expected: active_task.clone(),
                        got: task_id.to_string(),
                    });
                }
                if *active_gen != generation {
                    return Err(LeaseError::StaleGeneration {
                        expected: *active_gen,
                        got: generation,
                    });
                }
                if *paused {
                    return Err(LeaseError::LeasePaused(
                        pause_reason.clone().unwrap_or_else(|| "paused".into()),
                    ));
                }
                Ok(())
            }
            LeaseMode::Idle | LeaseMode::UserControl => Err(LeaseError::NoAgentLease),
        }
    }

    /// Immediately revokes any agent lease for user takeover and bumps generation.
    /// Returns the revoked `task_id` if an agent previously held control.
    pub fn takeover(&mut self, _reason: &str) -> (u64, Option<String>) {
        let revoked = self.active_task_id().map(str::to_string);
        self.generation += 1;
        self.mode = LeaseMode::UserControl;
        (self.generation, revoked)
    }

    /// Pauses an active agent lease (e.g. 5s disconnect watchdog or host lock) and bumps generation.
    pub fn pause_agent(&mut self, reason: impl Into<String>) -> Option<(String, u64)> {
        let reason_s = reason.into();
        match &mut self.mode {
            LeaseMode::AgentControl {
                task_id,
                generation,
                paused,
                pause_reason,
            } => {
                if !*paused {
                    self.generation += 1;
                    *generation = self.generation;
                    *paused = true;
                    *pause_reason = Some(reason_s);
                }
                Some((task_id.clone(), self.generation))
            }
            _ => None,
        }
    }

    pub fn pause_for_disconnect(&mut self) -> Option<(String, u64)> {
        self.pause_agent("client_disconnected")
    }

    pub fn pause_for_lock(&mut self) -> Option<(String, u64)> {
        self.pause_agent("host_locked")
    }

    /// Releases the lease back to idle (e.g. task completed, cancelled, or user releases control).
    pub fn release_to_idle(&mut self, expected_task_id: Option<&str>) -> u64 {
        if let Some(expected) = expected_task_id {
            if self.active_task_id() != Some(expected) {
                return self.generation;
            }
        }
        self.generation += 1;
        self.mode = LeaseMode::Idle;
        self.generation
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn monotonic_generation_and_takeover_revoke_stale_agent() {
        let mut lm = LeaseManager::new();
        let g1 = lm.acquire_agent("t-1");
        assert_eq!(g1, 1);
        assert!(lm.validate_agent_action("t-1", g1, false).is_ok());
        assert_eq!(
            lm.validate_agent_action("t-1", g1, true).unwrap_err(),
            LeaseError::HostLocked
        );
        assert_eq!(
            lm.validate_agent_action("t-2", g1, false).unwrap_err(),
            LeaseError::TaskMismatch {
                expected: "t-1".into(),
                got: "t-2".into()
            }
        );

        let (g2, revoked) = lm.takeover("user_touch");
        assert!(g2 > g1);
        assert_eq!(revoked.as_deref(), Some("t-1"));
        assert_eq!(
            lm.validate_agent_action("t-1", g1, false).unwrap_err(),
            LeaseError::NoAgentLease
        );

        let g3 = lm.acquire_agent("t-1");
        assert!(g3 > g2);
        // Old generation g1 still rejected
        assert_eq!(
            lm.validate_agent_action("t-1", g1, false).unwrap_err(),
            LeaseError::StaleGeneration {
                expected: g3,
                got: g1
            }
        );
    }

    #[test]
    fn pause_for_disconnect_and_lock_block_agent_actions() {
        let mut lm = LeaseManager::new();
        let g1 = lm.acquire_agent("t-9");
        let (tid, g2) = lm.pause_for_disconnect().unwrap();
        assert_eq!(tid, "t-9");
        assert!(g2 > g1);
        assert!(matches!(
            lm.validate_agent_action("t-9", g2, false),
            Err(LeaseError::LeasePaused(_))
        ));
    }
}
