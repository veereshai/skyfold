#!/usr/bin/env python3
"""Times one model step on whatever is on the phone's screen, and shows what the model answered.

    scripts/bench.sh "Open the first restaurant"
"""
import subprocess
import sys

import skyfold_model as m

task = sys.argv[1] if len(sys.argv) > 1 else "Open the first item on this screen"
subprocess.run(["adb", "forward", "tcp:8080", "tcp:8080"], check=True, capture_output=True)
jpeg, size = m.fit(m.phone_screenshot())
print(f"Task: {task}\nScreenshot: {size[0]}x{size[1]}")
m.ask("warm up", max_tokens=1)  # the app does this too, so the long system prompt is already cached
for label, thinking in (("thinking off", False), ("thinking on", True)):
    text, t, wall = m.ask(task, jpeg, thinking)
    print(f"\n[{label}] {m.timing(t, wall)}\n{text.strip()}")
