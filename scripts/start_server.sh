#!/usr/bin/env bash
# Starts llama-server on the phone, on the NPU, listening only on the phone's own 127.0.0.1:8080.
# It keeps running after you unplug the USB cable (until the phone restarts).
#   QUANT=Q4_0            model file to use
#   VISION_DEVICE=...     where the image encoder runs (MTMD_BACKEND_DEVICE), e.g. HTP0 or GPUOpenCL
#   FOREGROUND=1          run attached, to read errors while debugging
set -euo pipefail
QUANT="${QUANT:-Q4_0}"
D=/data/local/tmp/llama.cpp
G=/data/local/tmp/gguf
ENV="LD_LIBRARY_PATH=$D/lib GGML_HEXAGON_DEVICES=HTP0"
[ -n "${VISION_DEVICE:-}" ] && ENV="$ENV MTMD_BACKEND_DEVICE=$VISION_DEVICE"
# Two slots: slot 0 is pinned to agent steps so its prompt cache stays warm.
ARGS="-m $G/Sico-GUI-4B.$QUANT.gguf --mmproj $G/Sico-GUI-4B.mmproj-Q8_0.gguf --device HTP0 -np 2 -c 16384 --host 127.0.0.1 --port 8080 --jinja"

adb shell "pkill -f llama-server" || true
if [ "${FOREGROUND:-0}" = 1 ]; then
  exec adb shell "cd $D && $ENV ./bin/llama-server $ARGS"
fi
adb shell "cd $D && $ENV nohup ./bin/llama-server $ARGS > /data/local/tmp/skyfold-server.log 2>&1 &"
adb forward tcp:8080 tcp:8080 >/dev/null   # lets this script check the phone's server
echo "Starting… waiting for the model to load"
for i in $(seq 1 60); do
  if curl -s -m 2 http://127.0.0.1:8080/health | grep -q ok; then
    echo "Model server is up on the phone."; exit 0
  fi
  sleep 2
done
echo "Server didn't come up. Last log lines:"; adb shell tail -n 40 /data/local/tmp/skyfold-server.log; exit 1
