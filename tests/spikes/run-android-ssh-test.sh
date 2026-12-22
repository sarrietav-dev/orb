#!/usr/bin/env bash
set -euo pipefail

# Runs SshDualChannelAndroidTest against a temporary unprivileged sshd bound to
# 127.0.0.1:<port>, forwarded into the emulator via `adb reverse tcp:<port> tcp:<port>`.
# Never touches ~/.ssh or system sshd.

ADB="/home/sebas/Android/Sdk/platform-tools/adb"
TMPD="$(mktemp -d /tmp/orb-sshd-spike-XXXXXX)"
SSHD_PID=""
PORT="$(python3 -c 'import socket; s=socket.socket(); s.bind(("127.0.0.1",0)); print(s.getsockname()[1]); s.close()')"

cleanup() {
  if [[ -n "${SSHD_PID}" ]]; then
    kill "${SSHD_PID}" 2>/dev/null || true
    wait "${SSHD_PID}" 2>/dev/null || true
  fi
  "${ADB}" reverse --remove "tcp:${PORT}" 2>/dev/null || true
  rm -rf "${TMPD}"
}
trap cleanup EXIT

ssh-keygen -q -t ed25519 -N "" -f "${TMPD}/host_ed25519"
ssh-keygen -q -t ed25519 -N "" -f "${TMPD}/client_ed25519"
cp "${TMPD}/client_ed25519.pub" "${TMPD}/authorized_keys"
chmod 600 "${TMPD}/host_ed25519" "${TMPD}/client_ed25519" "${TMPD}/authorized_keys"

HOST_FP="$(ssh-keygen -lf "${TMPD}/host_ed25519.pub" -E sha256 | awk '{print $2}')"
USER_NAME="$(id -un)"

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
Subsystem sftp internal-sftp
LogLevel ERROR
EOF

/usr/bin/sshd -D -e -f "${TMPD}/sshd_config" &
SSHD_PID=$!
sleep 0.5

# Push ephemeral client key into :gliff-client test app cache directory
"${ADB}" reverse "tcp:${PORT}" "tcp:${PORT}"
"${ADB}" push "${TMPD}/client_ed25519" /data/local/tmp/orb_test_ed25519 >/dev/null
"${ADB}" shell "run-as dev.orb.gliff.test cp /data/local/tmp/orb_test_ed25519 cache/test_ed25519 && run-as dev.orb.gliff.test chmod 600 cache/test_ed25519 && rm -f /data/local/tmp/orb_test_ed25519"

echo "Running SshDualChannelAndroidTest against 127.0.0.1:${PORT} (user=${USER_NAME}, fp=${HOST_FP})"
"${ADB}" shell am instrument -w -r \
  -e class dev.orb.gliff.SshDualChannelAndroidTest \
  -e sshPort "${PORT}" \
  -e sshUser "${USER_NAME}" \
  -e sshHostFp "${HOST_FP}" \
  dev.orb.gliff.test/androidx.test.runner.AndroidJUnitRunner
