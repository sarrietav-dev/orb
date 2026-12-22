use anyhow::{Context, Result};
use rusqlite::{params, Connection};
use serde::{Deserialize, Serialize};
use serde_json::{Map, Value};
use std::os::unix::fs::PermissionsExt;
use std::path::Path;
use std::sync::Mutex;

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct TaskRecord {
    pub task_id: String,
    pub client_task_id: String,
    pub device_id: String,
    pub status: String,
    pub backend: String,
    pub created_at_ms: i64,
    pub updated_at_ms: i64,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct JournalEntry {
    pub seq: i64,
    pub task_id: Option<String>,
    pub event_type: String,
    pub payload: Value,
    pub created_at_ms: i64,
}

const REDACTED_KEYS: &[&str] = &[
    "transcript",
    "raw_transcript",
    "voice_text",
    "prompt",
    "password",
    "secret",
    "token",
    "private_key",
    "screenshot",
    "image",
    "image_base64",
    "reasoning",
    "thinking",
    "thought",
];

/// Strips sensitive/forbidden keys recursively before persisting anything in SQLite.
pub fn redact_event_payload(value: &Value) -> Value {
    match value {
        Value::Object(map) => {
            let mut out = Map::new();
            for (k, v) in map {
                let kl = k.to_ascii_lowercase();
                if REDACTED_KEYS.iter().any(|rk| kl == *rk || kl.contains("password") || kl.contains("secret")) {
                    out.insert(k.clone(), Value::String("[REDACTED]".into()));
                } else {
                    out.insert(k.clone(), redact_event_payload(v));
                }
            }
            Value::Object(out)
        }
        Value::Array(arr) => Value::Array(arr.iter().map(redact_event_payload).collect()),
        other => other.clone(),
    }
}

pub struct JournalStore {
    conn: Mutex<Connection>,
}

impl JournalStore {
    pub fn open(path: &Path) -> Result<Self> {
        if let Some(parent) = path.parent() {
            std::fs::create_dir_all(parent).with_context(|| format!("create {}", parent.display()))?;
            let mut perms = std::fs::metadata(parent)?.permissions();
            perms.set_mode(0o700);
            std::fs::set_permissions(parent, perms)?;
        }
        let conn = Connection::open(path).with_context(|| format!("open sqlite {}", path.display()))?;
        if path.exists() {
            let mut perms = std::fs::metadata(path)?.permissions();
            perms.set_mode(0o600);
            std::fs::set_permissions(path, perms)?;
        }
        Self::init(conn)
    }

    pub fn open_in_memory() -> Result<Self> {
        let conn = Connection::open_in_memory()?;
        Self::init(conn)
    }

    fn init(conn: Connection) -> Result<Self> {
        conn.execute_batch(
            "PRAGMA journal_mode = WAL;
             CREATE TABLE IF NOT EXISTS tasks (
                 task_id TEXT PRIMARY KEY,
                 client_task_id TEXT UNIQUE NOT NULL,
                 device_id TEXT NOT NULL,
                 status TEXT NOT NULL,
                 backend TEXT NOT NULL,
                 created_at_ms INTEGER NOT NULL,
                 updated_at_ms INTEGER NOT NULL
             );
             CREATE TABLE IF NOT EXISTS events (
                 seq INTEGER PRIMARY KEY AUTOINCREMENT,
                 task_id TEXT,
                 event_type TEXT NOT NULL,
                 payload_json TEXT NOT NULL,
                 created_at_ms INTEGER NOT NULL
             );
             CREATE TABLE IF NOT EXISTS approvals (
                 action_id TEXT PRIMARY KEY,
                 task_id TEXT NOT NULL,
                 device_id TEXT NOT NULL,
                 tool TEXT NOT NULL,
                 decision TEXT NOT NULL,
                 decided_at_ms INTEGER NOT NULL
             );",
        )?;
        Ok(Self {
            conn: Mutex::new(conn),
        })
    }

    /// Idempotent task creation keyed by `client_task_id`.
    /// Returns `(record, created_new)`.
    pub fn get_or_create_task(
        &self,
        task_id: &str,
        client_task_id: &str,
        device_id: &str,
        backend: &str,
        now_ms: i64,
    ) -> Result<(TaskRecord, bool)> {
        let conn = self.conn.lock().unwrap();
        if let Some(existing) = Self::find_by_client_id(&conn, client_task_id)? {
            return Ok((existing, false));
        }
        conn.execute(
            "INSERT INTO tasks (task_id, client_task_id, device_id, status, backend, created_at_ms, updated_at_ms)
             VALUES (?1, ?2, ?3, 'running', ?4, ?5, ?5)",
            params![task_id, client_task_id, device_id, backend, now_ms],
        )?;
        Ok((
            TaskRecord {
                task_id: task_id.into(),
                client_task_id: client_task_id.into(),
                device_id: device_id.into(),
                status: "running".into(),
                backend: backend.into(),
                created_at_ms: now_ms,
                updated_at_ms: now_ms,
            },
            true,
        ))
    }

    fn find_by_client_id(conn: &Connection, client_task_id: &str) -> Result<Option<TaskRecord>> {
        let mut stmt = conn.prepare(
            "SELECT task_id, client_task_id, device_id, status, backend, created_at_ms, updated_at_ms
             FROM tasks WHERE client_task_id = ?1",
        )?;
        let mut rows = stmt.query(params![client_task_id])?;
        if let Some(r) = rows.next()? {
            Ok(Some(TaskRecord {
                task_id: r.get(0)?,
                client_task_id: r.get(1)?,
                device_id: r.get(2)?,
                status: r.get(3)?,
                backend: r.get(4)?,
                created_at_ms: r.get(5)?,
                updated_at_ms: r.get(6)?,
            }))
        } else {
            Ok(None)
        }
    }

    pub fn get_task(&self, task_id: &str) -> Result<Option<TaskRecord>> {
        let conn = self.conn.lock().unwrap();
        let mut stmt = conn.prepare(
            "SELECT task_id, client_task_id, device_id, status, backend, created_at_ms, updated_at_ms
             FROM tasks WHERE task_id = ?1",
        )?;
        let mut rows = stmt.query(params![task_id])?;
        if let Some(r) = rows.next()? {
            Ok(Some(TaskRecord {
                task_id: r.get(0)?,
                client_task_id: r.get(1)?,
                device_id: r.get(2)?,
                status: r.get(3)?,
                backend: r.get(4)?,
                created_at_ms: r.get(5)?,
                updated_at_ms: r.get(6)?,
            }))
        } else {
            Ok(None)
        }
    }

    pub fn update_task_status(&self, task_id: &str, status: &str, now_ms: i64) -> Result<()> {
        let conn = self.conn.lock().unwrap();
        conn.execute(
            "UPDATE tasks SET status = ?1, updated_at_ms = ?2 WHERE task_id = ?3",
            params![status, now_ms, task_id],
        )?;
        Ok(())
    }

    pub fn append_event(
        &self,
        task_id: Option<&str>,
        event_type: &str,
        payload: &Value,
        now_ms: i64,
    ) -> Result<i64> {
        let clean = redact_event_payload(payload);
        let json_str = serde_json::to_string(&clean)?;
        let conn = self.conn.lock().unwrap();
        conn.execute(
            "INSERT INTO events (task_id, event_type, payload_json, created_at_ms)
             VALUES (?1, ?2, ?3, ?4)",
            params![task_id, event_type, json_str, now_ms],
        )?;
        Ok(conn.last_insert_rowid())
    }

    pub fn events_since(&self, after_seq: i64, limit: i64) -> Result<Vec<JournalEntry>> {
        let conn = self.conn.lock().unwrap();
        let mut stmt = conn.prepare(
            "SELECT seq, task_id, event_type, payload_json, created_at_ms
             FROM events WHERE seq > ?1 ORDER BY seq ASC LIMIT ?2",
        )?;
        let rows = stmt.query_map(params![after_seq, limit], |r| {
            let payload_s: String = r.get(3)?;
            let payload: Value = serde_json::from_str(&payload_s).unwrap_or(Value::Null);
            Ok(JournalEntry {
                seq: r.get(0)?,
                task_id: r.get(1)?,
                event_type: r.get(2)?,
                payload,
                created_at_ms: r.get(4)?,
            })
        })?;
        let mut out = Vec::new();
        for row in rows {
            out.push(row?);
        }
        Ok(out)
    }

    pub fn record_approval(
        &self,
        action_id: &str,
        task_id: &str,
        device_id: &str,
        tool: &str,
        decision: &str,
        decided_at_ms: i64,
    ) -> Result<()> {
        let conn = self.conn.lock().unwrap();
        conn.execute(
            "INSERT OR REPLACE INTO approvals (action_id, task_id, device_id, tool, decision, decided_at_ms)
             VALUES (?1, ?2, ?3, ?4, ?5, ?6)",
            params![action_id, task_id, device_id, tool, decision, decided_at_ms],
        )?;
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    #[test]
    fn idempotent_task_creation_and_redacted_events() {
        let store = JournalStore::open_in_memory().unwrap();
        let (t1, created1) = store.get_or_create_task("t-1", "client-abc", "dev-1", "claude", 100).unwrap();
        let (t2, created2) = store.get_or_create_task("t-2", "client-abc", "dev-1", "claude", 200).unwrap();
        assert!(created1);
        assert!(!created2);
        assert_eq!(t1.task_id, t2.task_id);

        let seq = store
            .append_event(
                Some("t-1"),
                "task.progress",
                &json!({
                    "step": "open_app",
                    "transcript": "secret voice command",
                    "password": "hunter2",
                    "nested": { "screenshot": "base64png", "thinking": "chain of thought" }
                }),
                101,
            )
            .unwrap();
        assert_eq!(seq, 1);

        let evs = store.events_since(0, 10).unwrap();
        assert_eq!(evs.len(), 1);
        let p = &evs[0].payload;
        assert_eq!(p["step"], "open_app");
        assert_eq!(p["transcript"], "[REDACTED]");
        assert_eq!(p["password"], "[REDACTED]");
        assert_eq!(p["nested"]["screenshot"], "[REDACTED]");
        assert_eq!(p["nested"]["thinking"], "[REDACTED]");
    }
}
