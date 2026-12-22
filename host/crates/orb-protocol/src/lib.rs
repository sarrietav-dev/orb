//! Orb v1 JSON-Lines control protocol (separate from Gliff video/input channel).
//!
//! Framing: UTF-8 JSON objects separated by LF (`\n`), strictly bounded to
//! [`MAX_LINE_BYTES`]. Zero logs on stdout.

use serde::{Deserialize, Serialize};
use serde_json::Value;
use thiserror::Error;
use tokio::io::{AsyncBufRead, AsyncBufReadExt, AsyncWrite, AsyncWriteExt};

pub const PROTOCOL_VERSION: u16 = 1;
pub const MAX_LINE_BYTES: usize = 256 * 1024;

pub const ERR_INVALID_JSON: &str = "invalid_json";
pub const ERR_LINE_TOO_LONG: &str = "line_too_long";
pub const ERR_UNSUPPORTED_VERSION: &str = "unsupported_version";
pub const ERR_UNKNOWN_METHOD: &str = "unknown_method";
pub const ERR_INVALID_PARAMS: &str = "invalid_params";
pub const ERR_UNAUTHORIZED: &str = "unauthorized";
pub const ERR_CONFLICT: &str = "conflict";
pub const ERR_STALE_FOCUS: &str = "stale_focus";
pub const ERR_HOST_LOCKED: &str = "host_locked";
pub const ERR_INTERNAL: &str = "internal";

#[derive(Debug, Error)]
pub enum ProtocolError {
    #[error("io: {0}")]
    Io(#[from] std::io::Error),
    #[error("line exceeded max length of {MAX_LINE_BYTES} bytes")]
    LineTooLong,
    #[error("invalid json: {0}")]
    Json(#[from] serde_json::Error),
    #[error("unsupported protocol version {0} (expected {PROTOCOL_VERSION})")]
    UnsupportedVersion(u16),
    #[error("eof")]
    Eof,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
pub struct RpcRequest {
    pub v: u16,
    pub id: String,
    pub method: String,
    #[serde(default)]
    pub params: Value,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
pub struct RpcError {
    pub code: String,
    pub message: String,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
pub struct RpcResponse {
    pub v: u16,
    pub id: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub result: Option<Value>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub error: Option<RpcError>,
}

impl RpcResponse {
    pub fn ok(id: impl Into<String>, result: Value) -> Self {
        Self {
            v: PROTOCOL_VERSION,
            id: id.into(),
            result: Some(result),
            error: None,
        }
    }

    pub fn err(id: impl Into<String>, code: impl Into<String>, message: impl Into<String>) -> Self {
        Self {
            v: PROTOCOL_VERSION,
            id: id.into(),
            result: None,
            error: Some(RpcError {
                code: code.into(),
                message: message.into(),
            }),
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
pub struct RpcEvent {
    pub v: u16,
    pub event: String,
    pub seq: u64,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub task_id: Option<String>,
    pub data: Value,
}

impl RpcEvent {
    pub fn new(event: impl Into<String>, seq: u64, task_id: Option<String>, data: Value) -> Self {
        Self {
            v: PROTOCOL_VERSION,
            event: event.into(),
            seq,
            task_id,
            data,
        }
    }
}

#[derive(Debug, Clone, Copy, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "lowercase")]
pub enum FocusEditability {
    Editable,
    NonEditable,
    Unknown,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
pub struct FocusState {
    pub window_id: String,
    pub window_class: String,
    pub output_id: String,
    pub epoch: u64,
    pub editable: FocusEditability,
    pub sensitive: bool,
    pub xwayland: bool,
}

#[derive(Debug, Clone, Copy, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "lowercase")]
pub enum LeaseOwner {
    None,
    Agent,
    User,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
pub struct LeaseState {
    pub owner: LeaseOwner,
    pub generation: u64,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub task_id: Option<String>,
}

#[derive(Debug, Clone, Copy, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "snake_case")]
pub enum TaskState {
    Queued,
    Running,
    WaitingApproval,
    WaitingClarification,
    Paused,
    Cancelling,
    Completed,
    Failed,
    Cancelled,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
pub struct OutputSummary {
    pub name: String,
    pub width: u32,
    pub height: u32,
    pub scale: f64,
    pub focused: bool,
}

/// Read a single UTF-8 JSON line bounded by [`MAX_LINE_BYTES`] (prevents OOM).
pub async fn read_bounded_line<R: AsyncBufRead + Unpin>(
    reader: &mut R,
) -> Result<String, ProtocolError> {
    let mut buf = Vec::with_capacity(256);
    loop {
        let available = reader.fill_buf().await?;
        if available.is_empty() {
            if buf.is_empty() {
                return Err(ProtocolError::Eof);
            }
            break;
        }
        if let Some(pos) = available.iter().position(|&b| b == b'\n') {
            if buf.len() + pos > MAX_LINE_BYTES {
                reader.consume(pos + 1);
                return Err(ProtocolError::LineTooLong);
            }
            buf.extend_from_slice(&available[..pos]);
            reader.consume(pos + 1);
            break;
        } else {
            let take = available.len();
            if buf.len() + take > MAX_LINE_BYTES {
                reader.consume(take);
                return Err(ProtocolError::LineTooLong);
            }
            buf.extend_from_slice(available);
            reader.consume(take);
        }
    }
    if buf.last() == Some(&b'\r') {
        buf.pop();
    }
    String::from_utf8(buf).map_err(|e| {
        ProtocolError::Io(std::io::Error::new(std::io::ErrorKind::InvalidData, e))
    })
}

pub fn parse_request(line: &str) -> Result<RpcRequest, ProtocolError> {
    if line.len() > MAX_LINE_BYTES {
        return Err(ProtocolError::LineTooLong);
    }
    let req: RpcRequest = serde_json::from_str(line)?;
    if req.v != PROTOCOL_VERSION {
        return Err(ProtocolError::UnsupportedVersion(req.v));
    }
    Ok(req)
}

pub async fn write_json_line<W: AsyncWrite + Unpin, T: Serialize>(
    writer: &mut W,
    value: &T,
) -> Result<(), ProtocolError> {
    let mut bytes = serde_json::to_vec(value)?;
    if bytes.len() > MAX_LINE_BYTES {
        return Err(ProtocolError::LineTooLong);
    }
    bytes.push(b'\n');
    writer.write_all(&bytes).await?;
    writer.flush().await?;
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;
    use tokio::io::BufReader;

    #[test]
    fn round_trips_request_response_and_event() {
        let req = RpcRequest {
            v: PROTOCOL_VERSION,
            id: "req-1".into(),
            method: "hello".into(),
            params: json!({"device_id": "samsung-s24"}),
        };
        let line = serde_json::to_string(&req).unwrap();
        assert_eq!(parse_request(&line).unwrap(), req);

        let rsp = RpcResponse::ok("req-1", json!({"ok": true}));
        let rsp_line = serde_json::to_string(&rsp).unwrap();
        let back: RpcResponse = serde_json::from_str(&rsp_line).unwrap();
        assert_eq!(back, rsp);

        let ev = RpcEvent::new("task.progress", 18, Some("t42".into()), json!({"status": "Opening"}));
        let ev_line = serde_json::to_string(&ev).unwrap();
        let ev_back: RpcEvent = serde_json::from_str(&ev_line).unwrap();
        assert_eq!(ev_back, ev);
    }

    #[test]
    fn rejects_wrong_version_and_malformed_json() {
        let bad_ver = r#"{"v":2,"id":"r1","method":"hello","params":{}}"#;
        assert!(matches!(
            parse_request(bad_ver),
            Err(ProtocolError::UnsupportedVersion(2))
        ));
        assert!(matches!(
            parse_request("{not valid json"),
            Err(ProtocolError::Json(_))
        ));
    }

    #[tokio::test]
    async fn rejects_oversized_line_without_oom() {
        let mut huge = vec![b'a'; MAX_LINE_BYTES + 16];
        huge.push(b'\n');
        let mut reader = BufReader::new(&huge[..]);
        assert!(matches!(
            read_bounded_line(&mut reader).await,
            Err(ProtocolError::LineTooLong)
        ));
    }

    #[tokio::test]
    async fn reads_crlf_and_lf_lines_cleanly() {
        let data = b"{\"v\":1}\r\n{\"v\":2}\n";
        let mut reader = BufReader::new(&data[..]);
        assert_eq!(read_bounded_line(&mut reader).await.unwrap(), r#"{"v":1}"#);
        assert_eq!(read_bounded_line(&mut reader).await.unwrap(), r#"{"v":2}"#);
        assert!(matches!(
            read_bounded_line(&mut reader).await,
            Err(ProtocolError::Eof)
        ));
    }
}
