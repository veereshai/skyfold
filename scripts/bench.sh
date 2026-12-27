#!/usr/bin/env bash
# Benchmarks model steps on the phone. With --devices, restarts the server once per
# vision-encoder setting so you can compare NPU, GPU and CPU for the image part.
#   scripts/bench.sh "Open the first restaurant"
#   scripts/bench.sh --devices "Open the first restaurant"
set -euo pipefail
cd "$(dirname "$0")/.."
[ -x .bench-venv/bin/python ] || { python3 -m venv .bench-venv && .bench-venv/bin/pip -q install pillow; }
if [ "${1:-}" = "--devices" ]; then
  shift
  for dev in "" HTP0 GPUOpenCL; do
    echo "===== vision encoder: ${dev:-default} ====="
    VISION_DEVICE="$dev" scripts/start_server.sh || { echo "(server failed with this setting)"; continue; }
    .bench-venv/bin/python scripts/bench.py "$@"
  done
else
  .bench-venv/bin/python scripts/bench.py "$@"
fi
