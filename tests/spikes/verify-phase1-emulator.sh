#!/usr/bin/env bash
set -euo pipefail

# Live Phase 1 end-to-end emulator verification & screenshot/GIF capture.
# Never modifies ~/.ssh or user Hyprland configs.

REPO_ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
ADB="/home/sebas/Android/Sdk/platform-tools/adb"
ANDROID_CLI="/home/sebas/Android/Sdk/cmdline-tools/latest/bin/android"
MEDIA_DIR="${REPO_ROOT}/docs/media/phase-1"
mkdir -p "${MEDIA_DIR}"

APK="${REPO_ROOT}/android/app/build/outputs/apk/debug/app-debug.apk"
TMPD="$(mktemp -d /tmp/orb-p1-verify-XXXXXX)"
SSHD_PID=""
ORB_HOST_PID=""
PORT="$(python3 -c 'import socket; s=socket.socket(); s.bind(("127.0.0.1",0)); print(s.getsockname()[1]); s.close()')"

cleanup() {
  "${ADB}" shell settings put system user_rotation 0 2>/dev/null || true
  "${ADB}" shell settings put system accelerometer_rotation 1 2>/dev/null || true
  [[ -n "${SSHD_PID}" ]] && kill "${SSHD_PID}" 2>/dev/null || true
  [[ -n "${ORB_HOST_PID}" ]] && kill "${ORB_HOST_PID}" 2>/dev/null || true
  "${ADB}" reverse --remove "tcp:${PORT}" 2>/dev/null || true
  rm -rf "${TMPD}"
}
trap cleanup EXIT

HYPR_SIG="$(hyprctl instances | awk '/^instance /{sub(/:$/,"",$2); print $2; exit}')"
USER_NAME="$(id -un)"
UID_NUM="$(id -u)"

# 1. Start temporary orb-host
"${REPO_ROOT}/host/target/debug/orb-host" --socket "${TMPD}/orb.sock" >/dev/null 2>"${TMPD}/orb-host.log" &
ORB_HOST_PID=$!
sleep 0.4

# 2. Ephemeral sshd with wrapper passing Hyprland env + orbctl/gliff-server path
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

# Wait for emulator boot
"${ADB}" wait-for-device
for _ in $(seq 1 40); do
  [[ "$("${ADB}" shell getprop sys.boot_completed | tr -d '\r')" == "1" ]] && break
  sleep 1
done

"${ADB}" reverse "tcp:${PORT}" "tcp:${PORT}"
"${ADB}" shell pm uninstall dev.orb.app.spike >/dev/null 2>&1 || true
"${ADB}" install "${APK}" >/dev/null

# Push ephemeral key into app cache dir
"${ADB}" push "${TMPD}/client_ed25519" /data/local/tmp/orb_p1_ed25519 >/dev/null
"${ADB}" shell "run-as dev.orb.app.spike mkdir -p cache && run-as dev.orb.app.spike cp /data/local/tmp/orb_p1_ed25519 cache/ed25519.pem && run-as dev.orb.app.spike chmod 600 cache/ed25519.pem && rm -f /data/local/tmp/orb_p1_ed25519"
APP_KEY_PATH="$("${ADB}" shell "run-as dev.orb.app.spike pwd" | tr -d '\r')/cache/ed25519.pem"

# A. Onboarding screenshot (fresh app, no saved host)
"${ADB}" shell settings put system accelerometer_rotation 0
"${ADB}" shell settings put system user_rotation 0
"${ADB}" shell am start -W -n dev.orb.app.spike/dev.orb.app.MainActivity >/dev/null
sleep 2
"${ANDROID_CLI}" screen capture -o "${MEDIA_DIR}/onboarding-add-computer.png"

# B. Live Omarchy stream (portrait) — quote fingerprint with single quotes so adb shell preserves +/=
"${ADB}" shell am force-stop dev.orb.app.spike
"${ADB}" shell "am start -W -n dev.orb.app.spike/dev.orb.app.QaLaunchActivity --es host '127.0.0.1' --ei port ${PORT} --es user '${USER_NAME}' --es label 'Omarchy Host' --es output 'HDMI-A-1' --es fingerprint '${HOST_FP}' --es keyPath '${APP_KEY_PATH}'" >/tmp/orb_am_start.log
cat /tmp/orb_am_start.log
sleep 5
"${ANDROID_CLI}" screen capture -o "${MEDIA_DIR}/live-desktop-portrait.png"

# Record short video clip while switching portrait -> landscape
"${ADB}" shell screenrecord --time-limit 6 /sdcard/orb_p1.mp4 &
REC_PID=$!
sleep 2
"${ADB}" shell settings put system user_rotation 1
sleep 3
wait "${REC_PID}" || true
"${ANDROID_CLI}" screen capture -o "${MEDIA_DIR}/live-desktop-landscape.png"
"${ADB}" pull /sdcard/orb_p1.mp4 "${TMPD}/orb_p1.mp4" >/dev/null
"${ADB}" shell rm -f /sdcard/orb_p1.mp4
ffmpeg -y -i "${TMPD}/orb_p1.mp4" -vf "fps=8,scale=480:-1:flags=lanczos" -loop 0 "${MEDIA_DIR}/live-stream-demo.gif" >/dev/null 2>&1

# C. Disconnected stale overlay (kill ephemeral sshd + its forked session/gliff-server PIDs)
if [[ -f "${TMPD}/children.pids" ]]; then
  while read -r cpid; do
    kill -TERM "${cpid}" 2>/dev/null || true
  done < "${TMPD}/children.pids"
fi
pkill -TERM -P "${SSHD_PID}" 2>/dev/null || true
kill -TERM "${SSHD_PID}" 2>/dev/null || true
SSHD_PID=""
sleep 3
"${ADB}" shell settings put system user_rotation 0
sleep 1
"${ANDROID_CLI}" screen capture -o "${MEDIA_DIR}/disconnected-stale-overlay.png"

ls -lh "${MEDIA_DIR}"
echo "PHASE 1 VERIFICATION COMPLETE (fp=${HOST_FP})"
