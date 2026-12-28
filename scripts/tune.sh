#!/usr/bin/env bash
# Finds the fastest server settings that see the screen correctly:  scripts/tune.sh [--gpu]
set -euo pipefail
cd "$(dirname "$0")/.."
. scripts/device.sh
[ -x .bench-venv/bin/python ] || { python3 -m venv .bench-venv && .bench-venv/bin/pip -q install pillow; }
exec .bench-venv/bin/python scripts/tune.py "$@"
