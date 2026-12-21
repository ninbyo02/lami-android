#!/usr/bin/env bash
# Explicit user-scope setup. No system packages are changed unless requested.
set -euo pipefail
root="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd)"
if [[ "${1:-}" == "--install-system" ]]; then
  # Intentionally limited to the documented Ubuntu 24.04 environment.
  . /etc/os-release
  if [[ "${ID:-}" != ubuntu || "${VERSION_ID:-}" != 24.04 || "$(uname -m)" != x86_64 ]]; then
    echo "System provisioning supports Ubuntu 24.04 x86_64 (including WSL2)." >&2
    exit 1
  fi
  shift
  sudo apt-get update
  sudo apt-get install --no-install-recommends openjdk-21-jdk python3 python3-venv \
    git gh build-essential ca-certificates curl unzip zip cmake ninja-build
fi
exec python3 "$root/scripts/build_env.py" setup "$@"
