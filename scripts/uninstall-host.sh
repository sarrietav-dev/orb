#!/usr/bin/env bash
set -euo pipefail

systemctl --user disable --now orb-host 2>/dev/null || true
rm -f "${HOME}/.config/systemd/user/orb-host.service"
rm -f "${HOME}/.local/bin/orb-host" "${HOME}/.local/bin/orbctl"
systemctl --user daemon-reload 2>/dev/null || true
echo "Removed orb-host, orbctl, and orb-host.service"
