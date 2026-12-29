#!/usr/bin/env bash
# Builds llama.cpp for the Snapdragon NPU, prepares Sico-GUI-4B, and copies both to the phone.
# Run on a Mac or Linux computer, or in WSL on Windows, with the phone plugged in. See docs/SETUP.md.
# It can be run again at any time: finished downloads and the quantised model are kept.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
LLAMA="$ROOT/llama.cpp"
MODELS="$ROOT/models"
HF="https://huggingface.co/mradermacher/Sico-GUI-4B-GGUF/resolve/main"
PHONE_DIR=/data/local/tmp
QUANT="${QUANT:-Q4_0}"   # the Hexagon backend's documented examples all use Q4_0

# llama.cpp changes every day. This is the version SkyFold was tested with. LLAMA_COMMIT=master takes the newest.
LLAMA_COMMIT="${LLAMA_COMMIT:-fd36a77cf9f29abaabf0ab43dbd0667110077e15}"

missing=""
for tool in docker git cmake curl adb c++; do command -v "$tool" >/dev/null || missing="$missing $tool"; done
[ -z "$missing" ] || { echo "Please install these first:$missing (see docs/SETUP.md, step 1)"; exit 1; }
docker info >/dev/null 2>&1 || { echo "Docker isn't running, or you may not use it. Start it and try again. On Windows, also turn on Docker Desktop > Settings > Resources > WSL integration for your Ubuntu."; exit 1; }
. "$ROOT/scripts/device.sh"

echo "== 1/4 Getting llama.cpp"
if [ ! -d "$LLAMA/.git" ]; then
  git init -q "$LLAMA"
  git -C "$LLAMA" remote add origin https://github.com/ggml-org/llama.cpp
fi
if [ "$(git -C "$LLAMA" rev-parse -q --verify HEAD || true)" != "$LLAMA_COMMIT" ]; then
  git -C "$LLAMA" fetch -q --depth 1 origin "$LLAMA_COMMIT"
  git -C "$LLAMA" checkout -q --detach FETCH_HEAD
fi

echo "== 2/4 Building llama.cpp for Android + Hexagon NPU (Docker toolchain)"
docker run --rm -u "$(id -u):$(id -g)" --volume "$LLAMA:/workspace" --platform linux/amd64 \
  ghcr.io/snapdragon-toolchain/arm64-android:v0.8 bash -c '
    cp docs/backend/snapdragon/CMakeUserPresets.json . &&
    cmake --preset arm64-android-snapdragon-release -B build-snapdragon &&
    cmake --build build-snapdragon -j &&
    cmake --install build-snapdragon --prefix pkg-adb/llama.cpp'

echo "== 3/4 Downloading Sico-GUI-4B and making a $QUANT copy"
mkdir -p "$MODELS"
download() { # an interrupted download goes on where it stopped
  [ -f "$MODELS/$1" ] && return
  curl -L --fail -C - -o "$MODELS/$1.part" "$HF/$1"
  mv "$MODELS/$1.part" "$MODELS/$1"
}
download Sico-GUI-4B.mmproj-Q8_0.gguf
if [ ! -f "$MODELS/Sico-GUI-4B.$QUANT.gguf" ]; then
  download Sico-GUI-4B.f16.gguf # only needed to make the smaller copy
  cmake -S "$LLAMA" -B "$LLAMA/build-host" -DCMAKE_BUILD_TYPE=Release -DLLAMA_CURL=OFF >/dev/null
  cmake --build "$LLAMA/build-host" --target llama-quantize -j
  "$LLAMA/build-host/bin/llama-quantize" "$MODELS/Sico-GUI-4B.f16.gguf" "$MODELS/Sico-GUI-4B.$QUANT.gguf.part" "$QUANT"
  mv "$MODELS/Sico-GUI-4B.$QUANT.gguf.part" "$MODELS/Sico-GUI-4B.$QUANT.gguf"
fi

echo "== 4/4 Copying to the phone"
adb shell mkdir -p "$PHONE_DIR/gguf"
adb push "$LLAMA/pkg-adb/llama.cpp" "$PHONE_DIR/"
adb push "$MODELS/Sico-GUI-4B.$QUANT.gguf" "$MODELS/Sico-GUI-4B.mmproj-Q8_0.gguf" "$PHONE_DIR/gguf/"

echo "Done. Next: scripts/tune.sh, or scripts/start_server.sh to use the default settings."
