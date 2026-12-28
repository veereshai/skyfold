"""Shared by bench.py and tune.py: talks to the phone's model server exactly like the app does."""
import base64, io, json, os, re, shutil, subprocess, time, urllib.error, urllib.request
from pathlib import Path

from PIL import Image, ImageStat

CORE = Path(__file__).resolve().parent.parent / "core/src/main/kotlin/ai/skyfold/core"
SYSTEM = re.search(r'val SYSTEM: String = """\n(.*?)""".trimIndent\(\)', (CORE / "Prompts.kt").read_text(), re.S).group(1)
RULES = re.search(r'val RULES: String = """\n(.*?)\n"""\.trim\(\)', (CORE / "ModelGrammar.kt").read_text(), re.S).group(1)
GRAMMAR = {
    False: "root ::= step\n" + RULES,
    True: 'root ::= [^<]{0,600} "</think>\\n" step\n' + RULES,
}
URL = "http://127.0.0.1:8080/v1/chat/completions"
_open = urllib.request.build_opener(urllib.request.ProxyHandler({})).open  # never send this through a proxy


def _post(body, timeout):
    req = urllib.request.Request(URL, body, {"Content-Type": "application/json"})
    try:
        with _open(req, timeout=timeout) as r:
            return r.read()
    except urllib.error.URLError as e:
        # In WSL with Windows' adb, the forwarded port is on the Windows side, which only a Windows program can reach.
        if not isinstance(e.reason, ConnectionRefusedError) or not shutil.which("curl.exe"):
            raise
    r = subprocess.run(["curl.exe", "-sS", "--fail-with-body", "--noproxy", "127.0.0.1", "-m", str(timeout),
                        "-H", "Content-Type: application/json", "--data-binary", "@-", URL], input=body, capture_output=True)
    if r.returncode:
        raise OSError(f"curl.exe: {(r.stderr + r.stdout).decode(errors='replace').strip()[:300]}")
    return r.stdout


def fit(img, max_side=1024):
    """Shrinks an image to the size the app sends and returns it as JPEG."""
    img = img.convert("RGB")
    scale = min(1.0, max_side / max(img.size))
    if scale < 1:
        img = img.resize((int(img.width * scale), int(img.height * scale)))
    buf = io.BytesIO()
    img.save(buf, "JPEG", quality=80)
    return buf.getvalue(), img.size


def _screencap(*args):
    out = subprocess.run(["adb", "exec-out", "screencap", *args, "-p"], capture_output=True).stdout
    start = out.find(b"\x89PNG")  # foldables print a warning before the picture
    if start < 0:
        return None
    try:
        img = Image.open(io.BytesIO(out[start:]))
        img.load()
        return img
    except OSError:
        return None


def phone_screenshot():
    """The screen that's on. A Fold has two, and plain screencap may pick the one that's off."""
    if os.environ.get("SKYFOLD_DISPLAY"):
        ids = [os.environ["SKYFOLD_DISPLAY"]]
    else:
        listing = subprocess.run(["adb", "shell", "dumpsys", "SurfaceFlinger", "--display-id"], capture_output=True, text=True).stdout
        ids = re.findall(r"^Display (\d+)", listing, re.M)
    shots = [s for s in ([_screencap("-d", i) for i in ids] if ids else [_screencap()]) if s]
    if not shots:
        raise SystemExit("Couldn't take a screenshot. Is the phone unlocked and listed by 'adb devices'?")
    # A screen that's off comes back as one flat colour, so keep the one with the most detail.
    return max(shots, key=lambda s: ImageStat.Stat(s.convert("L").resize((200, 200))).stddev[0])


def ask(task, jpeg=None, thinking=False, grammar=True, max_tokens=512, timeout=90):
    """One model step. Returns (raw text, server timings, wall seconds)."""
    content = [{"type": "text", "text": f"Task:\n{task}\n\nHistory:"}]
    if jpeg:
        content.append({"type": "image_url", "image_url": {"url": "data:image/jpeg;base64," + base64.b64encode(jpeg).decode()}})
    body = {
        "messages": [{"role": "system", "content": SYSTEM}, {"role": "user", "content": content}],
        "temperature": 0, "max_tokens": max_tokens, "cache_prompt": True, "id_slot": 0,
        "chat_template_kwargs": {"enable_thinking": thinking}, "reasoning_format": "none",
    }
    if grammar:
        body["grammar"] = GRAMMAR[thinking]
    t0 = time.time()
    d = json.loads(_post(json.dumps(body).encode(), timeout))
    return d["choices"][0]["message"].get("content") or "", d.get("timings", {}), time.time() - t0


def action(text):
    m = re.search(r"<tool_call>(.*?)</tool_call>", text.split("</think>")[-1], re.S)
    try:
        return json.loads(m.group(1)) if m else None
    except ValueError:
        return None


def timing(t, wall):
    return (f"{wall:5.1f}s | read {t.get('prompt_n', '?')} tokens in {t.get('prompt_ms', 0) / 1000:.1f}s ({t.get('cache_n', 0)} cached)"
            f" | wrote {t.get('predicted_n', '?')} in {t.get('predicted_ms', 0) / 1000:.1f}s ({t.get('predicted_per_second', 0):.1f}/s)")
