#!/usr/bin/env bash
# Builds llama.cpp for the Snapdragon NPU, prepares Sico-GUI-4B, and copies both to the phone.
# Run on a Mac or Linux computer with Docker, git, cmake, curl and adb, with the phone plugged in.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
LLAMA="$ROOT/llama.cpp"
MODELS="$ROOT/models"
HF="https://huggingface.co/mradermacher/Sico-GUI-4B-GGUF/resolve/main"
PHONE_DIR=/data/local/tmp
QUANT="${QUANT:-Q4_0}"   # the Hexagon backend's documented examples all use Q4_0

adb get-state >/dev/null || { echo "No phone found. Turn on USB debugging and run 'adb devices'."; exit 1; }

echo "== 1/4 Getting llama.cpp"
[ -d "$LLAMA/.git" ] || git clone --depth 1 https://github.com/ggml-org/llama.cpp "$LLAMA"

echo "== 2/4 Building llama.cpp for Android + Hexagon NPU (Docker toolchain)"
docker run --rm -u "$(id -u):$(id -g)" --volume "$LLAMA:/workspace" --platform linux/amd64 \
  ghcr.io/snapdragon-toolchain/arm64-android:v0.8 bash -c '
    cp docs/backend/snapdragon/CMakeUserPresets.json . &&
    cmake --preset arm64-android-snapdragon-release -B build-snapdragon &&
    cmake --build build-snapdragon -j &&
    cmake --install build-snapdragon --prefix pkg-adb/llama.cpp'

echo "== 3/4 Downloading Sico-GUI-4B and making a $QUANT copy"
mkdir -p "$MODELS"
[ -f "$MODELS/Sico-GUI-4B.f16.gguf" ] || curl -L --fail -o "$MODELS/Sico-GUI-4B.f16.gguf" "$HF/Sico-GUI-4B.f16.gguf"
[ -f "$MODELS/Sico-GUI-4B.mmproj-Q8_0.gguf" ] || curl -L --fail -o "$MODELS/Sico-GUI-4B.mmproj-Q8_0.gguf" "$HF/Sico-GUI-4B.mmproj-Q8_0.gguf"
if [ ! -f "$MODELS/Sico-GUI-4B.$QUANT.gguf" ]; then
  cmake -S "$LLAMA" -B "$LLAMA/build-host" -DCMAKE_BUILD_TYPE=Release -DLLAMA_CURL=OFF >/dev/null
  cmake --build "$LLAMA/build-host" --target llama-quantize -j
  "$LLAMA/build-host/bin/llama-quantize" "$MODELS/Sico-GUI-4B.f16.gguf" "$MODELS/Sico-GUI-4B.$QUANT.gguf" "$QUANT"
fi

echo "== 4/4 Copying to the phone"
adb shell mkdir -p "$PHONE_DIR/gguf"
adb push "$LLAMA/pkg-adb/llama.cpp" "$PHONE_DIR/"
adb push "$MODELS/Sico-GUI-4B.$QUANT.gguf" "$MODELS/Sico-GUI-4B.mmproj-Q8_0.gguf" "$PHONE_DIR/gguf/"

echo "Done. Next: scripts/start_server.sh"
