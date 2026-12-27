#!/usr/bin/env python3
"""Times one Sico-GUI step on the phone's llama-server, so you can see where the seconds go.

Takes a real screenshot of whatever is on the phone, sends it with the same prompt the app uses,
and prints prompt (image) time, generation time and tokens/s, with thinking off and on.

    python3 scripts/bench.py "Open the first restaurant"        # uses adb forward tcp:8080
"""
import base64, io, json, re, subprocess, sys, time, urllib.request
from pathlib import Path

try:
    from PIL import Image
except ImportError:
    sys.exit("Needs Pillow: python3 -m pip install pillow  (or run scripts/bench.sh)")

ROOT = Path(__file__).resolve().parent.parent
PROMPTS = (ROOT / "core/src/main/kotlin/ai/skyfold/core/Prompts.kt").read_text()
SYSTEM = re.search(r'val SYSTEM: String = """\n(.*?)""".trimIndent\(\)', PROMPTS, re.S).group(1)
TASK = sys.argv[1] if len(sys.argv) > 1 else "Open the first item on this screen"
URL = "http://127.0.0.1:8080/v1/chat/completions"


def screenshot(max_side):
    png = subprocess.run(["adb", "exec-out", "screencap", "-p"], capture_output=True, check=True).stdout
    img = Image.open(io.BytesIO(png)).convert("RGB")
    scale = min(1.0, max_side / max(img.size))
    if scale < 1:
        img = img.resize((int(img.width * scale), int(img.height * scale)))
    buf = io.BytesIO()
    img.save(buf, "JPEG", quality=80)
    return buf.getvalue(), img.size


def step(jpeg, thinking, slot):
    body = {
        "messages": [
            {"role": "system", "content": SYSTEM},
            {"role": "user", "content": [
                {"type": "text", "text": f"Task:\n{TASK}\n\nHistory:"},
                {"type": "image_url", "image_url": {"url": "data:image/jpeg;base64," + base64.b64encode(jpeg).decode()}},
            ]},
        ],
        "temperature": 0, "max_tokens": 4096 if thinking else 384,
        "cache_prompt": True, "id_slot": slot,
        "chat_template_kwargs": {"enable_thinking": thinking},
    }
    req = urllib.request.Request(URL, json.dumps(body).encode(), {"Content-Type": "application/json"})
    t0 = time.time()
    with urllib.request.urlopen(req, timeout=600) as r:
        d = json.load(r)
    wall = time.time() - t0
    t = d.get("timings", {})
    out = d["choices"][0]["message"].get("content") or ""
    call = re.search(r"<tool_call>(.*?)</tool_call>", out.split("</think>")[-1], re.S)
    print(f"  wall {wall:6.1f}s | prompt {t.get('prompt_n','?'):>5} tok in {t.get('prompt_ms',0)/1000:5.1f}s"
          f" (cached {t.get('cache_n',0)}) | generate {t.get('predicted_n','?'):>5} tok in {t.get('predicted_ms',0)/1000:5.1f}s"
          f" = {t.get('predicted_per_second',0):5.1f} tok/s")
    print(f"  action: {call.group(1).strip() if call else 'NONE (finish=' + str(d['choices'][0].get('finish_reason')) + ')'}")


subprocess.run(["adb", "forward", "tcp:8080", "tcp:8080"], check=True, capture_output=True)
for size in (768, 512):
    jpeg, dims = screenshot(size)
    # The second run with the same prefix shows the benefit of the warm prompt cache.
    for label, thinking in (("thinking off, first run", False), ("thinking off, cache warm", False), ("thinking on", True)):
        print(f"[screenshot {dims[0]}x{dims[1]}, {label}]")
        step(jpeg, thinking, slot=0)
