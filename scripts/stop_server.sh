#!/usr/bin/env bash
adb shell "pkill -f '[l]lama-server'" && echo "Stopped." || echo "Not running."
