#!/usr/bin/env bash
set -euo pipefail

# Live Phase 3 verification on Hyprland workspace 9 + Android 36 emulator.
# Runs real orb-host + real orbctl mcp-desktop (--agent scripted-test --allow-test-backend)
# + real gliff-server 0.5.1 + ephemeral sshd. Restores original workspace on exit.

REPO_ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
ADB="/home/sebas/Android/Sdk/platform-tools/adb"
ANDROID_CLI="/home/sebas/Android/Sdk/cmdline-tools/latest/bin/android"
MEDIA_DIR="${REPO_ROOT}/docs/media/phase-3"
mkdir -p "${MEDIA_DIR}"

APK="${REPO_ROOT}/android/app/build/outputs/apk/debug/app-debug.apk"
TMPD="$(mktemp -d /tmp/orb-p3-verify-XXXXXX)"
SSHD_PID=""
ORB_HOST_PID=""
FOOT_PID=""
PORT="$(python3 -c 'import socket; s=socket.socket(); s.bind(("127.0.0.1",0)); print(s.getsockname()[1]); s.close()')"

HYPR_SIG="$(hyprctl instances | awk '/^instance /{sub(/:$/,"",$2); print $2; exit}')"
USER_NAME="$(id -un)"
UID_NUM="$(id -u)"
export XDG_RUNTIME_DIR="/run/user/${UID_NUM}"
export WAYLAND_DISPLAY="wayland-1"
export HYPRLAND_INSTANCE_SIGNATURE="${HYPR_SIG}"
export DBUS_SESSION_BUS_ADDRESS="unix:path=/run/user/${UID_NUM}/bus"

ORIG_WS="$(hyprctl -i "${HYPR_SIG}" -j activeworkspace | python3 -c 'import sys,json; print(json.load(sys.stdin)["id"])')"

cleanup() {
  if [[ -f "${TMPD}/children.pids" ]]; then
    while read -r cpid; do kill -TERM "${cpid}" 2>/dev/null || true; done < "${TMPD}/children.pids"
  fi
  [[ -n "${SSHD_PID}" ]] && pkill -TERM -P "${SSHD_PID}" 2>/dev/null || true
  [[ -n "${SSHD_PID}" ]] && kill "${SSHD_PID}" 2>/dev/null || true
  [[ -n "${ORB_HOST_PID}" ]] && kill "${ORB_HOST_PID}" 2>/dev/null || true
  [[ -n "${FOOT_PID}" ]] && kill "${FOOT_PID}" 2>/dev/null || true
  hyprctl -i "${HYPR_SIG}" dispatch "hl.dsp.focus({ workspace = \"${ORIG_WS}\" })" >/dev/null 2>&1 || true
  "${ADB}" shell settings put system user_rotation 0 2>/dev/null || true
  "${ADB}" reverse --remove "tcp:${PORT}" 2>/dev/null || true
  rm -rf "${TMPD}"
}
trap cleanup EXIT

# 1. Switch to workspace 9 with a real visible terminal window
hyprctl -i "${HYPR_SIG}" dispatch "hl.dsp.focus({ workspace = \"9\" })" >/dev/null 2>&1
sleep 0.3
foot -T "orb-p3-workspace" sh -c "echo 'Orb Phase 3 — Mediated Agent & Takeover Verification'; echo 'Host: orb-host-rs + orbctl mcp-desktop'; sleep 60" >/dev/null 2>&1 &
FOOT_PID=$!
sleep 0.6

# 2. Start temporary orb-host (explicit --allow-test-backend for deterministic UI capture)
"${REPO_ROOT}/host/target/debug/orb-host" --socket "${TMPD}/orb.sock" --state-dir "${TMPD}/state" --agent scripted-test --allow-test-backend >/dev/null 2>"${TMPD}/orb-host.log" &
ORB_HOST_PID=$!
sleep 0.4

# 3. Ephemeral sshd
ssh-keygen -q -t ed25519 -N "" -f "${TMPD}/host_ed25519"
ssh-keygen -q -t ed25519 -N "" -f "${TMPD}/client_ed25519"
HOST_FP="$(ssh-keygen -lf "${TMPD}/host_ed25519.pub" -E sha256 | awk '{print $2}')"

cat > "${TMPD}/ssh_dispatch.sh" <<EOF
#!/usr/bin/env bash
export XDG_RUNTIME_DIR="/run/user/${UID_NUM}"
export WAYLAND_DISPLAY="wayland-1"
export HYPRLAND_INSTANCE_SIGNATURE="${HYPR_SIG}"
export DBUS_SESSION_BUS_ADDRESS="unix:path=/run/user/${UID_NUM}/bus"
case "\${SSH_ORIGINAL_COMMAND:-}" in
  *"orbctl rpc --stdio")
    echo \$\$ >> "${TMPD}/children.pids"
    exec "${REPO_ROOT}/host/target/debug/orbctl" --socket "${TMPD}/orb.sock" rpc --stdio
    ;;
  gliff-server\ --stdio*)
    echo \$\$ >> "${TMPD}/children.pids"
    exec /usr/bin/\${SSH_ORIGINAL_COMMAND}
    ;;
  *)
    echo "Denied command: \${SSH_ORIGINAL_COMMAND:-}" >&2
    exit 126
    ;;
esac
EOF
chmod +x "${TMPD}/ssh_dispatch.sh"
echo "command=\"${TMPD}/ssh_dispatch.sh\",no-port-forwarding,no-agent-forwarding,no-pty $(cat "${TMPD}/client_ed25519.pub")" > "${TMPD}/authorized_keys"
chmod 600 "${TMPD}/host_ed25519" "${TMPD}/client_ed25519" "${TMPD}/authorized_keys"

cat > "${TMPD}/sshd_config" <<EOF
Port ${PORT}
ListenAddress 127.0.0.1
HostKey ${TMPD}/host_ed25519
AuthorizedKeysFile ${TMPD}/authorized_keys
PidFile ${TMPD}/sshd.pid
StrictModes no
PasswordAuthentication no
KbdInteractiveAuthentication no
PubkeyAuthentication yes
AllowUsers ${USER_NAME}
LogLevel ERROR
EOF

/usr/bin/sshd -D -e -f "${TMPD}/sshd_config" &
SSHD_PID=$!
sleep 0.5

# 4. Install Phase 3 APK & push client key
"${ADB}" wait-for-device
"${ADB}" reverse "tcp:${PORT}" "tcp:${PORT}"
"${ADB}" shell pm uninstall dev.orb.app.spike >/dev/null 2>&1 || true
"${ADB}" install "${APK}" >/dev/null
"${ADB}" push "${TMPD}/client_ed25519" /data/local/tmp/orb_p3_ed25519 >/dev/null
"${ADB}" shell "run-as dev.orb.app.spike mkdir -p cache && run-as dev.orb.app.spike cp /data/local/tmp/orb_p3_ed25519 cache/ed25519.pem && run-as dev.orb.app.spike chmod 600 cache/ed25519.pem && rm -f /data/local/tmp/orb_p3_ed25519"
APP_KEY_PATH="$("${ADB}" shell "run-as dev.orb.app.spike pwd" | tr -d '\r')/cache/ed25519.pem"

find_and_tap() {
  local needle="$1"
  "${ADB}" shell uiautomator dump /sdcard/orb_p3.xml >/dev/null 2>&1 || true
  local xy
  xy="$("${ADB}" shell cat /sdcard/orb_p3.xml 2>/dev/null | python3 -c '
import re, sys, xml.etree.ElementTree as ET
needle = sys.argv[1]
try:
    root = ET.fromstring(sys.stdin.read())
    for n in root.iter("node"):
        if needle.lower() in (n.attrib.get("text") or "").lower():
            m = re.match(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", n.attrib.get("bounds",""))
            if m:
                x1,y1,x2,y2 = map(int, m.groups())
                print((x1+x2)//2, (y1+y2)//2); break
except Exception: pass
' "${needle}" || true)"
  if [[ -n "${xy}" ]]; then
    echo "Tapping '${needle}' at ${xy}"
    "${ADB}" shell input tap ${xy}
    return 0
  fi
  return 1
}

ensure_landscape() {
  local cur_w
  cur_w="$("${ADB}" shell dumpsys window displays | python3 -c 'import re,sys; m=re.search(r"cur=(\d+)x(\d+)", sys.stdin.read()); print(m.group(1) if m else 1080)')"
  if [[ "${cur_w}" -lt 1500 ]]; then
    "${ADB}" shell input tap 990 140
    sleep 0.6
    find_and_tap "Landscape" || true
    sleep 1.5
  fi
}

# A. Processing status + Approval modal + Deny -> Completed (all real orb-host events!)
"${ADB}" shell settings put system accelerometer_rotation 0
"${ADB}" shell settings put system user_rotation 1
sleep 1
"${ADB}" shell "am start -W -n dev.orb.app.spike/dev.orb.app.QaLaunchActivity --es host '127.0.0.1' --ei port ${PORT} --es user '${USER_NAME}' --es label 'Omarchy Host' --es output 'HDMI-A-1' --es fingerprint '${HOST_FP}' --es keyPath '${APP_KEY_PATH}' --es submitTask 'approve close'" >/dev/null
sleep 4
ensure_landscape
"${ANDROID_CLI}" screen capture -o "${MEDIA_DIR}/approval-modal.png"

# Start recording GIF covering Deny -> Completed -> Takeover
"${ADB}" shell screenrecord --time-limit 10 /sdcard/orb_p3.mp4 &
REC_PID=$!
sleep 0.5
find_and_tap "Deny" || true
sleep 1.5
"${ANDROID_CLI}" screen capture -o "${MEDIA_DIR}/task-completed-live.png"

# B. Trigger takeover flow: start real long-running agent task, capture Processing pill, then touch desktop!
"${ADB}" shell am force-stop dev.orb.app.spike
"${ADB}" shell "am start -W -n dev.orb.app.spike/dev.orb.app.QaLaunchActivity --es host '127.0.0.1' --ei port ${PORT} --es user '${USER_NAME}' --es label 'Omarchy Host' --es output 'HDMI-A-1' --es fingerprint '${HOST_FP}' --es keyPath '${APP_KEY_PATH}' --es submitTask 'takeover demo'" >/dev/null
sleep 4
ensure_landscape
"${ANDROID_CLI}" screen capture -o "${MEDIA_DIR}/orb-processing-status.png"

# Real user touch directly on the desktop video interrupts the agent lease -> "You have control"
"${ADB}" shell input tap 900 500
sleep 1.2
"${ANDROID_CLI}" screen capture -o "${MEDIA_DIR}/takeover-banner.png"

wait "${REC_PID}" || true
"${ADB}" pull /sdcard/orb_p3.mp4 "${TMPD}/orb_p3.mp4" >/dev/null 2>&1 || true
"${ADB}" shell rm -f /sdcard/orb_p3.mp4 /sdcard/orb_p3.xml
if [[ -f "${TMPD}/orb_p3.mp4" ]]; then
  ffmpeg -y -i "${TMPD}/orb_p3.mp4" -vf "fps=6,scale=640:-1:flags=lanczos" -loop 0 "${MEDIA_DIR}/agent-flow-demo.gif" >/dev/null 2>&1
fi

ls -lh "${MEDIA_DIR}"
echo "PHASE 3 VERIFICATION COMPLETE"
