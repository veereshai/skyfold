#!/usr/bin/env python3
"""Finds server settings that are both correct and fast on this phone.

For each setting it restarts the model server, shows the model a drawn phone screen and asks it to
tap named things on it. A setting only counts if the taps land on the right things. The fastest one
that passes is saved to scripts/server.env, and start_server.sh uses it from then on.

    scripts/tune.sh            # about 1 minute per setting
    scripts/tune.sh --gpu      # also try the image encoder on the GPU (slow first start)
    scripts/tune.sh --compare  # also try settings known or suspected to be bad, to see what they do
"""
import os
import statistics
import subprocess
import sys
from pathlib import Path

from PIL import Image, ImageDraw, ImageFont

import skyfold_model as m

HERE = Path(__file__).resolve().parent
SAFE = "GGML_HEXAGON_HOSTBUF=0"
PRECISE = SAFE + " GGML_HEXAGON_MM_SELECT=2 GGML_HEXAGON_OPLOWER=0"
CONFIGS = [  # name, language model device, image encoder device, extra settings, layers on the device
    ("NPU, images on NPU", "HTP0", "HTP0", SAFE, "99"),
    ("NPU, images on CPU", "HTP0", "none", SAFE, "99"),
    ("NPU high precision, images on CPU", "HTP0", "none", PRECISE, "99"),
    ("CPU only", "none", "none", "", "99"),
]
if "--gpu" in sys.argv:
    CONFIGS.insert(2, ("NPU, images on GPU", "HTP0", "GPUOpenCL", SAFE, "99"))
COMPARE_ONLY = []  # reported, but never saved
if "--compare" in sys.argv:
    COMPARE_ONLY = [
        ("NPU, no memory workaround", "HTP0", "HTP0", "", "99"),
        ("first SkyFold version", "HTP0", "HTP0", "", "auto"),  # it let llama.cpp choose the layers
    ]
PASS = 4  # of the 5 taps below


def test_screen():
    """A drawn maps-like screen, the shape of the Fold's cover display, and where each target is."""
    img = Image.new("RGB", (1080, 1720), "#f4f4f4")
    d = ImageDraw.Draw(img)
    font = ImageFont.load_default(size=46)
    boxes = {}

    def box(name, xy, fill, ink="black"):
        d.rounded_rectangle(xy, 28, fill=fill)
        d.text(((xy[0] + xy[2]) / 2, (xy[1] + xy[3]) / 2), name, font=font, fill=ink, anchor="mm")
        boxes[name] = xy

    box("Search here", (40, 60, 1040, 190), "white", "#666666")
    for i, name in enumerate(("Coffee", "Gas", "Parking")):
        box(name, (40 + i * 340, 240, 360 + i * 340, 350), "#dbe7ff")
    for i, name in enumerate(("Reston Town Center", "Lake Anne Plaza", "Dulles Airport")):
        box(name, (40, 430 + i * 260, 1040, 650 + i * 260), "white")
    box("Directions", (560, 1260, 1040, 1390), "#1a73e8", "white")
    for i, name in enumerate(("Explore", "Saved", "Settings")):
        box(name, (40 + i * 340, 1560, 360 + i * 340, 1690), "#e6e6e6")
    return img, boxes


IMG, BOXES = test_screen()
JPEG, _ = m.fit(IMG)
TARGETS = ("Directions", "Lake Anne Plaza", "Settings", "Gas", "Search here")


def hit(act, name):
    if not act or act.get("action_type") != "click":
        return False
    x, y = act["coordinate"][0] * IMG.width / 1000, act["coordinate"][1] * IMG.height / 1000
    x0, y0, x1, y1 = BOXES[name]
    return x0 <= x <= x1 and y0 <= y <= y1


def start(device, vision, hexenv, ngl):
    env = dict(os.environ, DEVICE=device, VISION_DEVICE=vision, HEX_ENV=hexenv, NGL=ngl)
    return subprocess.run([str(HERE / "start_server.sh")], env=env).returncode == 0


def trial():
    m.ask("warm up", max_tokens=1)
    hits, times = 0, []
    for name in TARGETS:
        text, t, wall = m.ask(f'Tap "{name}"', JPEG)
        ok = hit(m.action(text), name)
        hits += ok
        times.append(wall)
        print(f"  {'ok  ' if ok else 'MISS'} tap {name!r}: {m.timing(t, wall)}")
        if not ok:
            print(f"       answered: {text.split('</think>')[-1].strip()[:200]!r}")
        if len(times) - hits > len(TARGETS) - PASS:
            print("  too many misses, moving on")
            break
    return hits, statistics.median(times)


results = []
for name, *cfg in CONFIGS + COMPARE_ONLY:
    print(f"\n===== {name} =====", flush=True)
    if not start(*cfg):
        results.append((name, "didn't start", None, None))
        continue
    try:
        # Without the grammar, garbage shows up as garbage. This tells a broken setting from a bad guess.
        text, _, _ = m.ask('Tap "Directions"', JPEG, grammar=False, max_tokens=80)
        print(f"  free-form answer: {text.split('</think>')[-1].strip()[:240]!r}")
        hits, secs = trial()
    except OSError as e:
        results.append((name, f"failed: {e}", None, None))
        continue
    results.append((name, f"{hits} right", secs, cfg if hits >= PASS else None))

print("\n===== Summary =====")
for name, verdict, secs, cfg in results:
    print(f"{'PASS' if cfg is not None else 'fail'}  {name:36} {verdict:14} {f'{secs:.1f}s per step' if secs else ''}")

passed = [r for r in results[:len(CONFIGS)] if r[3] is not None]
if not passed:
    sys.exit("\nNo setting passed, so nothing was saved. Don't use model commands yet; paste this output in the thread.")
name, _, secs, best = min(passed, key=lambda r: r[2])
device, vision, hexenv, ngl = best
(HERE / "server.env").write_text(
    f"# Written by scripts/tune.sh: {name}, {secs:.1f}s per step\n"
    f'DEVICE="${{DEVICE-{device}}}"\nVISION_DEVICE="${{VISION_DEVICE-{vision}}}"\nHEX_ENV="${{HEX_ENV-{hexenv}}}"\nNGL="${{NGL-{ngl}}}"\n'
)
print(f"\nBest: {name}. Saved to scripts/server.env. Restarting the server with it.")
sys.exit(0 if start(*best) else 1)
