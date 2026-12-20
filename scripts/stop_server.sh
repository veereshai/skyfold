#!/usr/bin/env bash
adb shell "pkill -f llama-server" && echo "Stopped." || echo "Not running."
