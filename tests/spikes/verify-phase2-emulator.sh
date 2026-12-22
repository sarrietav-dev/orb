#!/usr/bin/env bash
set -euo pipefail

# Live Phase 2 verification on Hyprland workspace 9 + Android 36 emulator.
# Never modifies ~/.ssh, ~/.config/hypr, or agent configs. Restores workspace on exit.

REPO_ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
ADB="/home/sebas/Android/Sdk/platform-tools/adb"
ANDROID_CLI="/home/sebas/Android/Sdk/cmdline-tools/latest/bin/android"
MEDIA_DIR="${REPO_ROOT}/docs/media/phase-2"
mkdir -p "${MEDIA_DIR}"

APK="${REPO_ROOT}/android/app/build/outputs/apk/debug/app-debug.apk"
TMPD="$(mktemp -d /tmp/orb-p2-verify-XXXXXX)"
SSHD_PID=""
ORB_HOST_PID=""
GTK_PID=""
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
  [[ -n "${GTK_PID}" ]] && kill "${GTK_PID}" 2>/dev/null || true
  [[ -n "${FOOT_PID}" ]] && kill "${FOOT_PID}" 2>/dev/null || true
  hyprctl -i "${HYPR_SIG}" dispatch "hl.dsp.focus({ workspace = \"${ORIG_WS}\" })" >/dev/null 2>&1 || \
    hyprctl -i "${HYPR_SIG}" dispatch workspace "${ORIG_WS}" >/dev/null 2>&1 || true
  "${ADB}" shell settings put system user_rotation 0 2>/dev/null || true
  "${ADB}" reverse --remove "tcp:${PORT}" 2>/dev/null || true
  rm -rf "${TMPD}"
}
trap cleanup EXIT

# 1. Start temporary orb-host
"${REPO_ROOT}/host/target/debug/orb-host" --socket "${TMPD}/orb.sock" >/dev/null 2>"${TMPD}/orb-host.log" &
ORB_HOST_PID=$!
sleep 0.5

# 2. Switch to workspace 9 (Hyprland 0.57.2 Lua IPC with legacy fallback)
hyprctl -i "${HYPR_SIG}" dispatch "hl.dsp.focus({ workspace = \"9\" })" >/dev/null 2>&1 || \
  hyprctl -i "${HYPR_SIG}" dispatch workspace 9 >/dev/null 2>&1
sleep 0.4

# 3. Verify foot terminal reports focus.state == "unknown" (never auto-pops keyboard)
foot -T "orb-p2-foot" sh -c "echo 'Orb Phase 2 Terminal — focus stays unknown'; sleep 20" >/dev/null 2>&1 &
FOOT_PID=$!
sleep 0.8
rpc_call() {
  python3 -c '
import json, socket, sys
sock_path, method, params_json = sys.argv[1], sys.argv[2], sys.argv[3]
s = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
s.settimeout(5.0)
s.connect(sock_path)
req = json.dumps({"v": 1, "id": "verify", "method": method, "params": json.loads(params_json)}) + "\n"
s.sendall(req.encode("utf-8"))
buf = b""
while True:
    chunk = s.recv(4096)
    if not chunk: break
    buf += chunk
    while b"\n" in buf:
        line, buf = buf.split(b"\n", 1)
        obj = json.loads(line.decode("utf-8"))
        if obj.get("id") == "verify":
            print(line.decode("utf-8"))
            s.close()
            sys.exit(0)
s.close()
sys.exit(1)
' "${TMPD}/orb.sock" "$1" "$2"
}

FOOT_FOCUS="$(rpc_call "focus.get" "{}")"
echo "FOOT focus.get => ${FOOT_FOCUS}"
python3 -c '
import json, sys
obj = json.loads(sys.argv[1])
st = obj["result"]["state"]
assert st == "unknown", f"expected unknown on foot, got {st}"
print("PASS: foot classified as unknown")
' "${FOOT_FOCUS}"

# 4. Launch real GTK3 Wayland text entry on workspace 9 and test Unicode input.text
OUT_TEXT_FILE="${TMPD}/gtk_entry.txt"
cat > "${TMPD}/gtk_entry.py" <<EOF
import gi, sys
gi.require_version('Gtk', '3.0')
from gi.repository import Gtk
win = Gtk.Window(title="Orb Phase 2 Entry")
win.set_default_size(640, 220)
box = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=12)
box.set_margin_top(24); box.set_margin_bottom(24)
box.set_margin_start(24); box.set_margin_end(24)
lbl = Gtk.Label(label="Orb Phase 2 — Wayland Unicode Entry")
entry = Gtk.Entry()
entry.set_placeholder_text("Waiting for orbctl input.text...")
def on_changed(e):
    with open("${OUT_TEXT_FILE}", "w", encoding="utf-8") as f:
        f.write(e.get_text())
entry.connect("changed", on_changed)
box.pack_start(lbl, False, False, 0)
box.pack_start(entry, False, False, 0)
win.add(box)
win.connect("destroy", Gtk.main_quit)
win.show_all()
entry.grab_focus()
Gtk.main()
EOF
GTK_A11Y=atspi NO_AT_BRIDGE=0 /usr/bin/python3 "${TMPD}/gtk_entry.py" >/tmp/orb_p2_gtk.log 2>&1 &
GTK_PID=$!
GTK_EPOCH=""
for _ in $(seq 1 20); do
  FOCUS_LINE="$(rpc_call "focus.get" "{}")"
  APP_ID="$(python3 -c 'import json,sys; print(json.loads(sys.argv[1])["result"]["app_id"])' "${FOCUS_LINE}")"
  if [[ "${APP_ID}" != "foot" && -n "${APP_ID}" ]]; then
    GTK_EPOCH="$(python3 -c 'import json,sys; print(json.loads(sys.argv[1])["result"]["epoch"])' "${FOCUS_LINE}")"
    break
  fi
  sleep 0.3
done
if [[ -z "${GTK_EPOCH}" ]]; then
  echo "GTK3 window did not gain focus! Log:" >&2
  cat /tmp/orb_p2_gtk.log >&2 || true
  exit 1
fi
sleep 0.3
UNICODE_SAMPLE="hola ñ á"
INPUT_PARAMS="$(python3 -c 'import json,sys; print(json.dumps({"text": sys.argv[1], "expected_focus_epoch": int(sys.argv[2])}))' "${UNICODE_SAMPLE}" "${GTK_EPOCH}")"
INPUT_RSP="$(rpc_call "input.text" "${INPUT_PARAMS}")"
echo "GTK focus => ${FOCUS_LINE}"
echo "GTK input.text => ${INPUT_RSP}"
sleep 0.5
ACTUAL_TEXT="$(cat "${OUT_TEXT_FILE}" 2>/dev/null || true)"
echo "GTK actual text => '${ACTUAL_TEXT}'"
python3 -c '
import sys
assert sys.argv[1] == sys.argv[2], f"Unicode mismatch: got {sys.argv[1]!r}, expected {sys.argv[2]!r}"
print("PASS: Wayland Unicode text injection exact match")
' "${ACTUAL_TEXT}" "${UNICODE_SAMPLE}"

# 5. Ephemeral sshd for live emulator verification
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

# 6. Install Phase 2 APK & connect live on emulator
"${ADB}" wait-for-device
"${ADB}" reverse "tcp:${PORT}" "tcp:${PORT}"
"${ADB}" shell pm uninstall dev.orb.app.spike >/dev/null 2>&1 || true
"${ADB}" install "${APK}" >/dev/null
"${ADB}" push "${TMPD}/client_ed25519" /data/local/tmp/orb_p2_ed25519 >/dev/null
"${ADB}" shell "run-as dev.orb.app.spike mkdir -p cache && run-as dev.orb.app.spike cp /data/local/tmp/orb_p2_ed25519 cache/ed25519.pem && run-as dev.orb.app.spike chmod 600 cache/ed25519.pem && rm -f /data/local/tmp/orb_p2_ed25519"
APP_KEY_PATH="$("${ADB}" shell "run-as dev.orb.app.spike pwd" | tr -d '\r')/cache/ed25519.pem"

"${ADB}" shell settings put system accelerometer_rotation 0
"${ADB}" shell settings put system user_rotation 1
sleep 1.5
"${ADB}" shell "am start -W -n dev.orb.app.spike/dev.orb.app.QaLaunchActivity --es host '127.0.0.1' --ei port ${PORT} --es user '${USER_NAME}' --es label 'Omarchy Host' --es output 'HDMI-A-1' --es fingerprint '${HOST_FP}' --es keyPath '${APP_KEY_PATH}'" >/dev/null
sleep 4
# Ensure emulator actually rotated to landscape via edge menu if user_rotation didn't apply to activity
CUR_W="$("${ADB}" shell dumpsys window displays | awk -F'[=x ]' '/cur=/{for(i=1;i<=NF;i++) if($i ~ /^[0-9]+$/){print $i; exit}}' || echo 1080)"
if [[ "${CUR_W}" -lt 1500 ]]; then
  "${ADB}" shell input tap 990 140
  sleep 0.6
  "${ADB}" shell uiautomator dump /sdcard/orb_menu.xml >/dev/null 2>&1 || true
  LAND_XY="$("${ADB}" shell cat /sdcard/orb_menu.xml 2>/dev/null | python3 -c '
import re, sys, xml.etree.ElementTree as ET
try:
    root = ET.fromstring(sys.stdin.read())
    for n in root.iter("node"):
        if "Landscape" in (n.attrib.get("text") or ""):
            m = re.match(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", n.attrib.get("bounds",""))
            if m:
                x1,y1,x2,y2 = map(int, m.groups())
                print((x1+x2)//2, (y1+y2)//2); break
except Exception: pass
' || true)"
  [[ -n "${LAND_XY}" ]] && "${ADB}" shell input tap ${LAND_XY}
  "${ADB}" shell rm -f /sdcard/orb_menu.xml
  sleep 2
fi
"${ANDROID_CLI}" screen capture -o "${MEDIA_DIR}/touch-and-cursor.png"

# Record short clip opening keyboard strip + expanding Keys tray
"${ADB}" shell screenrecord --time-limit 8 /sdcard/orb_p2.mp4 &
REC_PID=$!
sleep 1
# Tap floating Orb in bottom-end safe area (computed from actual display size)
read -r SCR_W SCR_H < <("${ADB}" shell dumpsys window displays | python3 -c '
import re, sys
txt = sys.stdin.read()
m = re.search(r"cur=(\d+)x(\d+)", txt)
print(m.group(1), m.group(2)) if m else print(2400, 1080)
')
ORB_X=$((SCR_W - 120))
ORB_Y=$((SCR_H - 120))
echo "Tapping Orb at: ${ORB_X} ${ORB_Y} (display ${SCR_W}x${SCR_H})"
"${ADB}" shell input tap "${ORB_X}" "${ORB_Y}"
sleep 2
"${ANDROID_CLI}" screen capture -o "${MEDIA_DIR}/keyboard-accessory-strip.png"
# Dump UI hierarchy to find exact center of Keys▸ button and tap it
"${ADB}" shell uiautomator dump /sdcard/orb_ui.xml >/dev/null 2>&1 || true
KEYS_XY="$("${ADB}" shell cat /sdcard/orb_ui.xml 2>/dev/null | python3 -c '
import re, sys, xml.etree.ElementTree as ET
raw = sys.stdin.read()
try:
    root = ET.fromstring(raw)
    for node in root.iter("node"):
        if "Keys" in (node.attrib.get("text") or ""):
            m = re.match(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", node.attrib.get("bounds",""))
            if m:
                x1,y1,x2,y2 = map(int, m.groups())
                print((x1+x2)//2, (y1+y2)//2)
                break
except Exception:
    pass
' || true)"
if [[ -n "${KEYS_XY}" ]]; then
  echo "Tapping Keys button at: ${KEYS_XY}"
  "${ADB}" shell input tap ${KEYS_XY}
  sleep 1.2
fi
"${ANDROID_CLI}" screen capture -o "${MEDIA_DIR}/keyboard-expanded-keys.png"
wait "${REC_PID}" || true
"${ADB}" pull /sdcard/orb_p2.mp4 "${TMPD}/orb_p2.mp4" >/dev/null
"${ADB}" shell rm -f /sdcard/orb_p2.mp4 /sdcard/orb_ui.xml
ffmpeg -y -i "${TMPD}/orb_p2.mp4" -vf "fps=8,scale=640:-1:flags=lanczos" -loop 0 "${MEDIA_DIR}/manual-control-demo.gif" >/dev/null 2>&1

ls -lh "${MEDIA_DIR}"
echo "PHASE 2 VERIFICATION COMPLETE"
