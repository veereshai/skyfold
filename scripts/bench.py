#!/usr/bin/env python3
"""Times one model step on whatever is on the phone's screen, and shows what the model answered.

    scripts/bench.sh "Open the first restaurant"
    scripts/bench.sh --sizes 'Tap "Display"' 'Tap "Battery"'    # does a bigger screenshot aim better?

Pictures with the tap marked go to captures/.
"""
import subprocess
import sys
from pathlib import Path

from PIL import ImageDraw

import skyfold_model as m

tasks = [a for a in sys.argv[1:] if a != "--sizes"] or ["Open the first item on this screen"]
if "--sizes" in sys.argv:
    runs = [(f"{size} px", size, False) for size in (768, 1024, 1280)]
else:
    runs = [("thinking off", 1024, False), ("thinking on", 1024, True)]
subprocess.run(["adb", "forward", "tcp:8080", "tcp:8080"], check=True, capture_output=True)
screen = m.phone_screenshot().convert("RGB")
print(f"Screen: {screen.width}x{screen.height}")
captures = Path(__file__).resolve().parent.parent / "captures"
captures.mkdir(exist_ok=True)
m.ask("warm up", max_tokens=1)  # the app does this too, so the long system prompt is already cached
for label, size, thinking in runs:
    jpeg, (w, h) = m.fit(screen, size)
    marked = screen.copy()
    draw = ImageDraw.Draw(marked)
    print(f"\n===== {label}, screenshot {w}x{h} =====")
    for i, task in enumerate(tasks, 1):
        text, t, wall = m.ask(task, jpeg, thinking)
        print(f"\n{i}. {task}\n{m.timing(t, wall)}\n{text.strip()}")
        act = m.action(text) or {}
        if "coordinate" in act:
            x, y = act["coordinate"][0] * screen.width / 1000, act["coordinate"][1] * screen.height / 1000
            draw.ellipse((x - 18, y - 18, x + 18, y + 18), outline="red", width=6)
            draw.text((x + 24, y - 24), str(i), fill="red", font_size=48)
    out = captures / f"bench-{label.replace(' ', '-')}.png"
    marked.save(out)
    print(f"\nTaps marked in {out}")
