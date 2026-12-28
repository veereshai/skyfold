#!/usr/bin/env bash
. "$(dirname "$0")/device.sh"
adb shell "pkill -f '[l]lama-server'" && echo "Stopped." || echo "Not running."
