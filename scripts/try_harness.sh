#!/usr/bin/env bash
# Optional sanity check before installing the app: drive the phone from your computer with
# Microsoft's own Sico-GUI harness, talking to llama-server on the phone through adb forward.
set -euo pipefail
. "$(cd "$(dirname "$0")" && pwd)/device.sh"
TASK="${1:-Open the Camera app}"
WORK="$(mktemp -d)"
git clone --depth 1 https://github.com/microsoft/Sico "$WORK/sico"
cd "$WORK/sico/evolution/model-evolver/sico-gui"
python3 -m venv .venv && .venv/bin/pip install -q -r requirements.txt
adb forward tcp:8080 tcp:8080
.venv/bin/python sico_gui.py --base-url http://127.0.0.1:8080/v1 --model sico --task "$TASK" --max-steps 10
