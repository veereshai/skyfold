#!/usr/bin/env bash
# Times one model step on the phone's current screen:  scripts/bench.sh "Open the first restaurant"
set -euo pipefail
cd "$(dirname "$0")/.."
. scripts/device.sh
[ -x .bench-venv/bin/python ] || { python3 -m venv .bench-venv && .bench-venv/bin/pip -q install pillow; }
exec .bench-venv/bin/python scripts/bench.py "$@"
