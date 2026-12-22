#!/usr/bin/env bash
set -euo pipefail
REPO_ROOT="$(cd "$(dirname "$0")/.." && pwd)"
if command -v orbctl >/dev/null 2>&1; then
  exec orbctl doctor "$@"
fi
exec cargo run --quiet --manifest-path "${REPO_ROOT}/host/Cargo.toml" --bin orbctl -- doctor "$@"
