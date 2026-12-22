#!/usr/bin/env bash
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "${REPO_ROOT}/host"
cargo build --release --workspace

install -d -m 0755 "${HOME}/.local/bin"
install -m 0755 target/release/orb-host "${HOME}/.local/bin/orb-host"
install -m 0755 target/release/orbctl "${HOME}/.local/bin/orbctl"

install -d -m 0755 "${HOME}/.config/systemd/user"
install -m 0644 "${REPO_ROOT}/scripts/orb-host.service" "${HOME}/.config/systemd/user/orb-host.service"

echo "Installed orb-host and orbctl to ~/.local/bin and unit to ~/.config/systemd/user/orb-host.service"
echo "Enable when ready: systemctl --user daemon-reload && systemctl --user enable --now orb-host"
