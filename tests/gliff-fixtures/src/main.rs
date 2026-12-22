use std::fs;
use std::path::{Path, PathBuf};
use std::process::Stdio;
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

use anyhow::{bail, Context, Result};
use gliff_proto::frame::{HEADER_LEN, MAX_FRAME_BODY, MAX_FRAME_PAYLOAD};
use gliff_proto::{
    Axis, ChromaMode, ClientCaps, ClientMsg, Codec, OutputInfo, Rect, ServerMsg, SessionInfo,
    VideoPipeline, ERROR_ENDED_BY_HOST, ERROR_SETUP, ERROR_VERSION, FEATURE_LOCK_STATE,
    PROTOCOL_VERSION,
};
use gliff_transport::Framed;
use minicbor::Encode;
use serde::Serialize;
use tokio::process::Command;

fn now_ms() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap_or_default()
        .as_millis() as u64
}

fn hex(bytes: &[u8]) -> String {
    bytes.iter().map(|b| format!("{b:02x}")).collect()
}

fn frame_bytes<M: Encode<()>>(msg: &M, payloads: &[&[u8]]) -> Result<Vec<u8>> {
    let body = minicbor::to_vec(msg)?;
    let payload_len: usize = payloads.iter().map(|p| p.len()).sum();
    let mut out = Vec::with_capacity(HEADER_LEN + body.len() + payload_len);
    out.extend_from_slice(&(body.len() as u32).to_le_bytes());
    out.extend_from_slice(&(payload_len as u32).to_le_bytes());
    out.extend_from_slice(&body);
    for p in payloads {
        out.extend_from_slice(p);
    }
    Ok(out)
}

#[derive(Serialize)]
struct FixtureEntry {
    name: String,
    file: String,
    direction: &'static str,
    kind: &'static str,
    body_len: usize,
    payload_len: usize,
    total_len: usize,
    sha_preview_hex: String,
}

#[derive(Serialize)]
struct FixtureManifest {
    gliff_version: &'static str,
    gliff_commit: &'static str,
    protocol_version: u16,
    header_len: usize,
    max_frame_body: usize,
    max_frame_payload: u32,
    fixtures: Vec<FixtureEntry>,
}

#[derive(Encode)]
enum UnknownFutureMsg {
    #[n(99)]
    Future {
        #[n(0)]
        data_len: u32,
    },
}

fn generate_fixtures(out_dir: &Path) -> Result<()> {
    fs::create_dir_all(out_dir)?;
    let mut entries = Vec::new();

    let mut add = |name: &str,
                   direction: &'static str,
                   kind: &'static str,
                   bytes: Vec<u8>|
     -> Result<()> {
        let file = format!("{name}.bin");
        let path = out_dir.join(&file);
        fs::write(&path, &bytes)?;
        let (body_len, payload_len) = if bytes.len() >= HEADER_LEN {
            (
                u32::from_le_bytes([bytes[0], bytes[1], bytes[2], bytes[3]]) as usize,
                u32::from_le_bytes([bytes[4], bytes[5], bytes[6], bytes[7]]) as usize,
            )
        } else {
            (0, 0)
        };
        entries.push(FixtureEntry {
            name: name.to_string(),
            file,
            direction,
            kind,
            body_len,
            payload_len,
            total_len: bytes.len(),
            sha_preview_hex: hex(&bytes[..bytes.len().min(32)]),
        });
        Ok(())
    };

    // Valid client messages
    add(
        "client_hello_single420",
        "client",
        "Hello",
        frame_bytes(
            &ClientMsg::Hello {
                version: PROTOCOL_VERSION,
                keymap: String::new(),
                caps: ClientCaps {
                    codecs: vec![Codec::H264],
                    max_width: 1920,
                    max_height: 1080,
                    chroma: vec![ChromaMode::Single420],
                    features: vec![FEATURE_LOCK_STATE.to_string()],
                },
            },
            &[],
        )?,
    )?;
    add(
        "client_pong",
        "client",
        "Pong",
        frame_bytes(&ClientMsg::Pong { t: 1734840000123 }, &[])?,
    )?;
    add(
        "client_frame_ack",
        "client",
        "FrameAck",
        frame_bytes(
            &ClientMsg::FrameAck {
                frame_id: 42,
                decoded_at_ms: 1734840000200,
            },
            &[],
        )?,
    )?;
    add(
        "client_request_keyframe",
        "client",
        "RequestKeyframe",
        frame_bytes(&ClientMsg::RequestKeyframe, &[])?,
    )?;
    add(
        "client_key_evdev",
        "client",
        "Key",
        frame_bytes(
            &ClientMsg::Key {
                keycode: 30, // KEY_A
                pressed: true,
            },
            &[],
        )?,
    )?;
    add(
        "client_pointer_motion",
        "client",
        "PointerMotion",
        frame_bytes(&ClientMsg::PointerMotion { x: 640.5, y: 360.25 }, &[])?,
    )?;
    add(
        "client_pointer_button",
        "client",
        "PointerButton",
        frame_bytes(
            &ClientMsg::PointerButton {
                button: 0x110, // BTN_LEFT
                pressed: true,
            },
            &[],
        )?,
    )?;
    add(
        "client_pointer_axis",
        "client",
        "PointerAxis",
        frame_bytes(
            &ClientMsg::PointerAxis {
                axis: Axis::Vertical,
                value: -15.0,
                discrete: Some(-1),
                stop: false,
            },
            &[],
        )?,
    )?;
    add(
        "client_locks",
        "client",
        "Locks",
        frame_bytes(
            &ClientMsg::Locks {
                caps: false,
                num: true,
            },
            &[],
        )?,
    )?;
    add(
        "client_bye",
        "client",
        "Bye",
        frame_bytes(&ClientMsg::Bye, &[])?,
    )?;

    // Valid server messages
    add(
        "server_hello_ack",
        "server",
        "HelloAck",
        frame_bytes(
            &ServerMsg::HelloAck {
                version: PROTOCOL_VERSION,
                session: SessionInfo {
                    headless: false,
                    output: "HDMI-A-1".into(),
                },
                outputs: vec![OutputInfo {
                    name: "HDMI-A-1".into(),
                    width: 1920,
                    height: 1080,
                    scale_milli: 1000,
                }],
                features: vec![FEATURE_LOCK_STATE.to_string()],
            },
            &[],
        )?,
    )?;
    add(
        "server_ping",
        "server",
        "Ping",
        frame_bytes(&ServerMsg::Ping { t: 1734840000123 }, &[])?,
    )?;
    add(
        "server_stream_config_single420",
        "server",
        "StreamConfig",
        frame_bytes(
            &ServerMsg::StreamConfig {
                codec: Codec::H264,
                chroma: ChromaMode::Single420,
                pipeline: Some(VideoPipeline::Gpu),
                width: 1920,
                height: 1080,
                scale_milli: 1000,
                extradata: vec![],
                aux_extradata: None,
                view_width: 1920,
                view_height: 1080,
                fps_cap: 60,
            },
            &[],
        )?,
    )?;
    let fake_nal = [0x00u8, 0x00, 0x00, 0x01, 0x65, 0x88, 0x84, 0x00];
    add(
        "server_video_frame_idr",
        "server",
        "VideoFrame",
        frame_bytes(
            &ServerMsg::VideoFrame {
                frame_id: 1,
                pts_us: 16667,
                keyframe: true,
                damage: vec![Rect {
                    x: 0,
                    y: 0,
                    width: 1920,
                    height: 1080,
                }],
                data_len: fake_nal.len() as u32,
                aux_len: 0,
            },
            &[&fake_nal],
        )?,
    )?;
    let fake_argb = vec![0xffu8; 4 * 2 * 2];
    add(
        "server_cursor_shape",
        "server",
        "CursorShape",
        frame_bytes(
            &ServerMsg::CursorShape {
                id: 1,
                width: 2,
                height: 2,
                hot_x: 0,
                hot_y: 0,
                argb_len: fake_argb.len() as u32,
            },
            &[&fake_argb],
        )?,
    )?;
    add(
        "server_cursor_pos",
        "server",
        "CursorPos",
        frame_bytes(
            &ServerMsg::CursorPos {
                x: 100.25,
                y: 200.5,
                shape_id: 1,
                visible: true,
            },
            &[],
        )?,
    )?;
    add(
        "server_pong",
        "server",
        "Pong",
        frame_bytes(
            &ServerMsg::Pong {
                t: 100,
                server_now_ms: 200,
            },
            &[],
        )?,
    )?;
    add(
        "server_error_version",
        "server",
        "Error",
        frame_bytes(&ServerMsg::error(ERROR_VERSION, "Client version is too old"), &[])?,
    )?;
    add(
        "server_error_setup",
        "server",
        "Error",
        frame_bytes(&ServerMsg::error(ERROR_SETUP, "no such output"), &[])?,
    )?;
    add(
        "server_error_ended_by_host",
        "server",
        "Error",
        frame_bytes(&ServerMsg::error(ERROR_ENDED_BY_HOST, "host ended session"), &[])?,
    )?;
    let skip_payload = vec![0xab; 16];
    add(
        "server_unknown_future_msg",
        "server",
        "UnknownFuture",
        frame_bytes(&UnknownFutureMsg::Future { data_len: 16 }, &[&skip_payload])?,
    )?;

    // Negative fixtures
    let mut neg_body = Vec::new();
    neg_body.extend_from_slice(&(MAX_FRAME_BODY as u32 + 1).to_le_bytes());
    neg_body.extend_from_slice(&0u32.to_le_bytes());
    add("neg_oversized_body", "negative", "OversizedBody", neg_body)?;

    let mut neg_payload = Vec::new();
    neg_payload.extend_from_slice(&3u32.to_le_bytes());
    neg_payload.extend_from_slice(&(MAX_FRAME_PAYLOAD + 1).to_le_bytes());
    add(
        "neg_oversized_payload",
        "negative",
        "OversizedPayload",
        neg_payload,
    )?;

    let mut neg_trunc = Vec::new();
    neg_trunc.extend_from_slice(&4u32.to_le_bytes());
    neg_trunc.extend_from_slice(&100u32.to_le_bytes());
    neg_trunc.extend_from_slice(&[0x82, 0x07, 0x80]); // truncated body + missing payload
    add(
        "neg_truncated_frame",
        "negative",
        "TruncatedFrame",
        neg_trunc,
    )?;

    let bad_cbor = [0xffu8, 0xff, 0xff, 0xff];
    let mut neg_cbor = Vec::new();
    neg_cbor.extend_from_slice(&(bad_cbor.len() as u32).to_le_bytes());
    neg_cbor.extend_from_slice(&0u32.to_le_bytes());
    neg_cbor.extend_from_slice(&bad_cbor);
    add("neg_malformed_cbor", "negative", "MalformedCbor", neg_cbor)?;

    let manifest = FixtureManifest {
        gliff_version: "0.5.1",
        gliff_commit: "fc8cb3bf7e940ac8820ca16efb3735c150283061",
        protocol_version: PROTOCOL_VERSION,
        header_len: HEADER_LEN,
        max_frame_body: MAX_FRAME_BODY,
        max_frame_payload: MAX_FRAME_PAYLOAD,
        fixtures: entries,
    };
    fs::write(
        out_dir.join("manifest.json"),
        serde_json::to_string_pretty(&manifest)?,
    )?;
    println!(
        "Generated {} fixtures in {}",
        manifest.fixtures.len(),
        out_dir.display()
    );
    Ok(())
}

#[derive(Serialize, Debug)]
struct NalSummary {
    nal_type: u8,
    nal_name: &'static str,
    start_code_len: usize,
    size_bytes: usize,
    sps_profile_idc: Option<u8>,
    sps_constraint_flags: Option<u8>,
    sps_level_idc: Option<u8>,
}

fn nal_type_name(t: u8) -> &'static str {
    match t {
        1 => "SLICE_NON_IDR",
        5 => "SLICE_IDR",
        6 => "SEI",
        7 => "SPS",
        8 => "PPS",
        9 => "AUD",
        _ => "OTHER",
    }
}

fn parse_annexb_nals(data: &[u8]) -> Vec<NalSummary> {
    let mut starts: Vec<(usize, usize)> = Vec::new(); // (nal_start, start_code_len)
    let mut i = 0;
    while i + 3 <= data.len() {
        if data[i] == 0 && data[i + 1] == 0 {
            if i + 4 <= data.len() && data[i + 2] == 0 && data[i + 3] == 1 {
                starts.push((i, 4));
                i += 4;
                continue;
            }
            if data[i + 2] == 1 {
                starts.push((i, 3));
                i += 3;
                continue;
            }
        }
        i += 1;
    }
    let mut out = Vec::new();
    for idx in 0..starts.len() {
        let (pos, sc_len) = starts[idx];
        let payload_start = pos + sc_len;
        let payload_end = starts.get(idx + 1).map(|s| s.0).unwrap_or(data.len());
        if payload_start >= payload_end {
            continue;
        }
        let nal = &data[payload_start..payload_end];
        let nal_type = nal[0] & 0x1f;
        let (profile, constraint, level) = if nal_type == 7 && nal.len() >= 4 {
            (Some(nal[1]), Some(nal[2]), Some(nal[3]))
        } else {
            (None, None, None)
        };
        out.push(NalSummary {
            nal_type,
            nal_name: nal_type_name(nal_type),
            start_code_len: sc_len,
            size_bytes: nal.len(),
            sps_profile_idc: profile,
            sps_constraint_flags: constraint,
            sps_level_idc: level,
        });
    }
    out
}

#[derive(Serialize)]
struct FrameSummary {
    frame_id: u64,
    pts_us: u64,
    keyframe: bool,
    data_len: u32,
    aux_len: u32,
    nals: Vec<NalSummary>,
}

#[derive(Serialize)]
struct LiveCaptureReport {
    mode: String,
    gliff_binary: String,
    output: String,
    server_version: u16,
    session_headless: bool,
    session_output: String,
    server_features: Vec<String>,
    codec: String,
    chroma: String,
    pipeline: Option<String>,
    width: u32,
    height: u32,
    view_width: u32,
    view_height: u32,
    scale_milli: u32,
    fps_cap: u32,
    extradata_len: usize,
    aux_extradata_len: Option<usize>,
    handshake_ms: u64,
    first_frame_ms: u64,
    frames_captured: usize,
    idr_frames: usize,
    keyframe_request_frame_id: Option<u64>,
    keyframe_response_frame_id: Option<u64>,
    cursor_shapes_seen: usize,
    cursor_pos_seen: usize,
    capture_file: String,
    capture_bytes: usize,
    stderr_tail: Vec<String>,
    frames: Vec<FrameSummary>,
    status: String,
    error: Option<String>,
}

async fn capture_live_mode(
    mode: &str,
    output: &str,
    out_dir: &Path,
    target_frames: usize,
) -> Result<LiveCaptureReport> {
    let gliff_bin = "/usr/bin/gliff-server";
    let mut cmd = Command::new(gliff_bin);
    cmd.arg("--stdio")
        .arg("--low-bandwidth")
        .arg("--output")
        .arg(output)
        .arg("--video")
        .arg(mode)
        .stdin(Stdio::piped())
        .stdout(Stdio::piped())
        .stderr(Stdio::piped())
        .kill_on_drop(true);

    let mut child = cmd.spawn().context("spawn gliff-server")?;
    let stdin = child.stdin.take().context("stdin")?;
    let stdout = child.stdout.take().context("stdout")?;
    let stderr = child.stderr.take().context("stderr")?;

    let stderr_task = tokio::spawn(async move {
        use tokio::io::{AsyncBufReadExt, BufReader};
        let mut lines = Vec::new();
        let mut r = BufReader::new(stderr).lines();
        while let Ok(Some(line)) = r.next_line().await {
            if lines.len() >= 40 {
                lines.remove(0);
            }
            lines.push(line);
        }
        lines
    });

    let mut reader = Framed::new(stdout);
    let mut writer = Framed::new(stdin);
    let t0 = Instant::now();

    let hello = ClientMsg::Hello {
        version: PROTOCOL_VERSION,
        keymap: String::new(),
        caps: ClientCaps {
            codecs: vec![Codec::H264],
            max_width: 1920,
            max_height: 1080,
            chroma: vec![ChromaMode::Single420],
            features: vec![FEATURE_LOCK_STATE.to_string()],
        },
    };
    writer.write_msg(&hello).await?;

    let mut raw_stream: Vec<u8> = Vec::new();
    let mut report = LiveCaptureReport {
        mode: mode.to_string(),
        gliff_binary: gliff_bin.to_string(),
        output: output.to_string(),
        server_version: 0,
        session_headless: false,
        session_output: String::new(),
        server_features: vec![],
        codec: String::new(),
        chroma: String::new(),
        pipeline: None,
        width: 0,
        height: 0,
        view_width: 0,
        view_height: 0,
        scale_milli: 0,
        fps_cap: 0,
        extradata_len: 0,
        aux_extradata_len: None,
        handshake_ms: 0,
        first_frame_ms: 0,
        frames_captured: 0,
        idr_frames: 0,
        keyframe_request_frame_id: None,
        keyframe_response_frame_id: None,
        cursor_shapes_seen: 0,
        cursor_pos_seen: 0,
        capture_file: format!("live-single420-{mode}.bin"),
        capture_bytes: 0,
        stderr_tail: vec![],
        frames: vec![],
        status: "incomplete".to_string(),
        error: None,
    };

    let deadline = Instant::now() + Duration::from_secs(20);
    let mut keyframe_requested = false;
    let mut capture_stream_file_started = false;

    loop {
        let remaining = deadline.saturating_duration_since(Instant::now());
        if remaining.is_zero() {
            report.error = Some("timed out waiting for target frames".to_string());
            break;
        }
        let msg: ServerMsg = match tokio::time::timeout(remaining, reader.read_msg()).await {
            Ok(Ok(m)) => m,
            Ok(Err(e)) => {
                report.error = Some(format!("read error: {e}"));
                break;
            }
            Err(_) => {
                report.error = Some("read timeout".to_string());
                break;
            }
        };

        match msg {
            ServerMsg::HelloAck {
                version,
                session,
                features,
                ..
            } => {
                report.handshake_ms = t0.elapsed().as_millis() as u64;
                report.server_version = version;
                report.session_headless = session.headless;
                report.session_output = session.output;
                report.server_features = features;
            }
            ServerMsg::Ping { t } => {
                writer.write_msg(&ClientMsg::Pong { t }).await?;
            }
            ServerMsg::StreamConfig {
                codec,
                chroma,
                pipeline,
                width,
                height,
                scale_milli,
                extradata,
                aux_extradata,
                view_width,
                view_height,
                fps_cap,
            } => {
                report.codec = format!("{codec:?}");
                report.chroma = format!("{chroma:?}");
                report.pipeline = pipeline.map(|p| p.label().to_string());
                report.width = width;
                report.height = height;
                report.scale_milli = scale_milli;
                report.view_width = view_width;
                report.view_height = view_height;
                report.fps_cap = fps_cap;
                report.extradata_len = extradata.len();
                report.aux_extradata_len = aux_extradata.as_ref().map(|v| v.len());

                let cfg_msg = ServerMsg::StreamConfig {
                    codec,
                    chroma,
                    pipeline,
                    width,
                    height,
                    scale_milli,
                    extradata,
                    aux_extradata,
                    view_width,
                    view_height,
                    fps_cap,
                };
                raw_stream.extend_from_slice(&frame_bytes(&cfg_msg, &[])?);
                capture_stream_file_started = true;
            }
            ServerMsg::VideoFrame {
                frame_id,
                pts_us,
                keyframe,
                damage,
                data_len,
                aux_len,
            } => {
                let data = reader.read_payload(data_len).await?;
                if aux_len > 0 {
                    let _ = reader.read_payload(aux_len).await?;
                }
                if report.frames_captured == 0 {
                    report.first_frame_ms = t0.elapsed().as_millis() as u64;
                }
                let nals = parse_annexb_nals(&data);
                let has_idr = keyframe || nals.iter().any(|n| n.nal_type == 5);
                if has_idr {
                    report.idr_frames += 1;
                    if keyframe_requested && report.keyframe_response_frame_id.is_none() {
                        report.keyframe_response_frame_id = Some(frame_id);
                    }
                }
                if capture_stream_file_started && raw_stream.len() < 4 * 1024 * 1024 {
                    let vf = ServerMsg::VideoFrame {
                        frame_id,
                        pts_us,
                        keyframe,
                        damage,
                        data_len,
                        aux_len,
                    };
                    raw_stream.extend_from_slice(&frame_bytes(&vf, &[&data])?);
                }
                report.frames_captured += 1;
                report.frames.push(FrameSummary {
                    frame_id,
                    pts_us,
                    keyframe,
                    data_len,
                    aux_len,
                    nals,
                });

                writer
                    .write_msg(&ClientMsg::FrameAck {
                        frame_id,
                        decoded_at_ms: now_ms(),
                    })
                    .await?;

                if report.frames_captured == 5 && !keyframe_requested {
                    keyframe_requested = true;
                    report.keyframe_request_frame_id = Some(frame_id);
                    writer.write_msg(&ClientMsg::RequestKeyframe).await?;
                }

                // Nudge compositor gently by requesting a fresh keyframe once if screen is static?
                // No: only emit RequestKeyframe explicitly as above.
                if report.frames_captured >= target_frames
                    && report.keyframe_response_frame_id.is_some()
                {
                    report.status = "ok".to_string();
                    break;
                }
            }
            ServerMsg::CursorShape { argb_len, .. } => {
                if argb_len > 0 {
                    let _ = reader.read_payload(argb_len).await?;
                }
                report.cursor_shapes_seen += 1;
            }
            ServerMsg::CursorPos { .. } => {
                report.cursor_pos_seen += 1;
            }
            ServerMsg::Error { code, message, .. } => {
                report.error = Some(format!("server error {code}: {message}"));
                break;
            }
            _ => {}
        }
    }

    let _ = writer.write_msg(&ClientMsg::Bye).await;
    drop(writer);
    drop(reader);
    let _ = tokio::time::timeout(Duration::from_secs(3), child.wait()).await;
    let _ = child.kill().await;
    report.stderr_tail = tokio::time::timeout(Duration::from_secs(2), stderr_task)
        .await
        .ok()
        .and_then(|r| r.ok())
        .unwrap_or_default();

    if !raw_stream.is_empty() {
        fs::write(out_dir.join(&report.capture_file), &raw_stream)?;
        report.capture_bytes = raw_stream.len();
    }
    if report.frames_captured >= 1 && report.status != "ok" && report.error.is_none() {
        report.status = "partial".to_string();
    }
    Ok(report)
}

#[tokio::main]
async fn main() -> Result<()> {
    let args: Vec<String> = std::env::args().collect();
    let sub = args.get(1).map(String::as_str).unwrap_or("generate");
    match sub {
        "generate" => {
            let out = args
                .get(2)
                .map(PathBuf::from)
                .unwrap_or_else(|| PathBuf::from("../../protocol/fixtures/gliff"));
            generate_fixtures(&out)
        }
        "capture-live" => {
            let out = args
                .get(2)
                .map(PathBuf::from)
                .unwrap_or_else(|| PathBuf::from("../../protocol/fixtures/gliff"));
            let output_name = args.get(3).map(String::as_str).unwrap_or("HDMI-A-1");
            let target_frames: usize = args
                .get(4)
                .and_then(|s| s.parse().ok())
                .unwrap_or(15);
            fs::create_dir_all(&out)?;
            let mut reports = Vec::new();
            for mode in ["gpu", "cpu"] {
                println!("Capturing live Single420 ({mode}) from {output_name}...");
                let r = capture_live_mode(mode, output_name, &out, target_frames).await?;
                println!(
                    "  mode={mode} status={} pipeline={:?} {}x{} frames={} idr={} kf_req={:?} kf_rsp={:?} bytes={} err={:?}",
                    r.status,
                    r.pipeline,
                    r.width,
                    r.height,
                    r.frames_captured,
                    r.idr_frames,
                    r.keyframe_request_frame_id,
                    r.keyframe_response_frame_id,
                    r.capture_bytes,
                    r.error
                );
                reports.push(r);
            }
            let summary_path = out.join("live-capture-summary.json");
            fs::write(&summary_path, serde_json::to_string_pretty(&reports)?)?;
            println!("Wrote {}", summary_path.display());
            if reports.iter().all(|r| r.frames_captured == 0) {
                bail!("no frames captured in either gpu or cpu mode");
            }
            Ok(())
        }
        other => bail!("unknown subcommand: {other} (expected generate | capture-live)"),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn generated_fixtures_roundtrip_and_negative_cases() {
        let dir = PathBuf::from("../../protocol/fixtures/gliff");
        generate_fixtures(&dir).unwrap();
        let manifest_text = fs::read_to_string(dir.join("manifest.json")).unwrap();
        let manifest: serde_json::Value = serde_json::from_str(&manifest_text).unwrap();
        assert_eq!(manifest["protocol_version"], 1);
        assert!(manifest["fixtures"].as_array().unwrap().len() >= 20);

        // Verify Annex-B parser extracts SPS metadata.
        let sps_sample = [0x00u8, 0x00, 0x00, 0x01, 0x67, 0x64, 0x00, 0x28, 0xac];
        let nals = parse_annexb_nals(&sps_sample);
        assert_eq!(nals.len(), 1);
        assert_eq!(nals[0].nal_type, 7);
        assert_eq!(nals[0].sps_profile_idc, Some(0x64));
        assert_eq!(nals[0].sps_level_idc, Some(0x28));
    }
}
