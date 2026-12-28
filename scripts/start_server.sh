#!/usr/bin/env bash
# Starts llama-server on the phone, listening only on the phone's own 127.0.0.1:8080.
# It keeps running after you unplug the USB cable (until the phone restarts).
#
# Settings come from the command line first, then scripts/server.env (written by scripts/tune.sh),
# then the defaults below:
#   QUANT=Q4_0            model file to use
#   DEVICE=HTP0           where the language model runs: HTP0 (NPU) or none (CPU)
#   VISION_DEVICE=HTP0    where the image encoder runs: HTP0 (NPU), none (CPU) or GPUOpenCL
#   NGL=99                model layers to put on DEVICE (99 = all)
#   POWER=balanced        how hard the NPU runs, from low_power_saver to burst. llama.cpp's own default is burst, which
#                         asks for full speed for as long as the server is up, even when it's idle
#   IDLE=180              seconds without a request before the model leaves memory (-1: never). The next request loads
#                         it again
#   HEX_ENV="..."         extra GGML_HEXAGON_* settings
#   WAIT=300              seconds to wait for the model to load
#   FOREGROUND=1          run attached, to read errors while debugging
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
. "$HERE/device.sh"
[ -f "$HERE/server.env" ] && . "$HERE/server.env"
QUANT="${QUANT-Q4_0}"
DEVICE="${DEVICE-HTP0}"
VISION_DEVICE="${VISION_DEVICE-HTP0}"
# Don't leave this to llama.cpp: the NPU doesn't report its memory, and with "auto" the model wrote nonsense on the Fold.
NGL="${NGL-99}"
# llama.cpp issue 32994: Qwen3.5-based models like Sico-GUI can write garbage on this chip with shared host buffers.
HEX_ENV="${HEX_ENV-GGML_HEXAGON_HOSTBUF=0}"
POWER="${POWER-balanced}"
IDLE="${IDLE-180}"

D=/data/local/tmp/llama.cpp
G=/data/local/tmp/gguf
LOG=/data/local/tmp/skyfold-server.log
CL=/data/local/tmp/skyfold-clcache   # keeps compiled GPU kernels, so only the first GPU start is slow
ENV="LD_LIBRARY_PATH=$D/lib GGML_HEXAGON_DEVICES=HTP0 GGML_HEXAGON_POWER_MODE=$POWER GGML_OPENCL_KERNEL_CACHE_DIR=$CL MTMD_BACKEND_DEVICE=$VISION_DEVICE $HEX_ENV"
# --cache-ram 0: by default the server keeps a copy of every earlier prompt, up to 8 GB. SkyFold never goes back to one,
# and after 360 of them the server held 6.5 GB on the Fold. Each slot's own cache still works without it.
# Two slots: slot 0 is pinned to agent steps so its prompt cache stays warm. They share the 10240 tokens: a step needs
# about 3000, and every extra 1000 takes memory from other apps. So does room for bigger images than the app sends
# (at most 1536 px, about 1500 tokens). Loaded, the server still takes about 5 GB.
ARGS="-m $G/Sico-GUI-4B.$QUANT.gguf --mmproj $G/Sico-GUI-4B.mmproj-Q8_0.gguf --device $DEVICE -ngl $NGL -np 2 -c 10240 --host 127.0.0.1 --port 8080 --jinja --cache-ram 0 --image-max-tokens 1500 --sleep-idle-seconds $IDLE"

# The [l] keeps pkill from matching the shell that runs it. Wait until the old server is really gone,
# or the health check below could be answered by it.
adb shell "mkdir -p $CL; pkill -f '[l]lama-server'; i=0; while pgrep -f '[l]lama-server' >/dev/null; do i=\$((i+1)); [ \$i -gt 10 ] && pkill -9 -f '[l]lama-server'; sleep 1; done; true"
if [ "${FOREGROUND:-0}" = 1 ]; then
  exec adb shell "cd $D && $ENV ./bin/llama-server $ARGS"
fi
# Only the server itself may go to the background, with no ties to this shell. Otherwise adb waits for it forever.
adb shell "cd $D || exit 1; $ENV nohup ./bin/llama-server $ARGS > $LOG 2>&1 < /dev/null &"
adb forward tcp:8080 tcp:8080 >/dev/null   # lets this script check the phone's server
echo "Starting (language model: $DEVICE, images: $VISION_DEVICE, power: $POWER, ${HEX_ENV:-no extra settings}). Loading the model…"
healthy() {
  curl -s -m 2 http://127.0.0.1:8080/health | grep -q ok && return 0
  # In WSL with Windows' adb, the forwarded port is on the Windows side, which only a Windows program can reach.
  command -v curl.exe >/dev/null && curl.exe -s -m 2 http://127.0.0.1:8080/health | grep -q ok
}
END=$((SECONDS + ${WAIT:-300}))
while [ $SECONDS -lt $END ]; do
  if healthy; then
    echo "Model server is up on the phone."; exit 0
  fi
  sleep 1
done
echo "Server didn't come up. Last log lines:"; adb shell tail -n 40 $LOG; exit 1
