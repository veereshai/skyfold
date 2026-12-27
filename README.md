# SkyFold

A voice agent that operates your Galaxy Z Fold 8 entirely on the phone: you talk, the phone uses itself.
No cloud API, and no screenshot ever leaves the device.

It rebuilds the setup Paolo Rosson showed on X ([demo](https://x.com/redp314/status/2133232180314669119),
[stack](https://x.com/redp314/status/2133233694177398815)). His code isn't public, so this is a fresh build of the same idea.

## How it works

```
 mic ──► speech to text ──► fast-path router ──┬─► accessibility tree ──► tap / type / scroll   (no model, ~0.1–0.3 s)
        (on-device)                            │
                                               └─► screenshot ──► Sico-GUI-4B on the NPU ──► action ──► safety check ──► do it
                                                                  (llama.cpp Hexagon backend)              (loop until done)
```

- **Most commands never touch the model.** "Open Maps", "tap settings", "search for ramen", "scroll down", "go back"
  are handled straight from Android's accessibility tree (`core/…/CommandRouter.kt`).
- **The model only wakes up when needed.** Anything else ("what's the cheapest ramen on this menu?") goes to
  Microsoft's [Sico-GUI-4B](https://huggingface.co/microsoft/Sico-GUI-4B), running in `llama-server` on the phone's NPU.
  It sees the screenshot and replies with one action at a time, using the exact prompt it was trained on.
- **Warm prompt cache.** Agent steps are pinned to one server slot with `cache_prompt`, so the long system prompt is
  processed once and each step only pays for the new screenshot.
- **Safety rails** (`core/…/SafetyPolicy.kt`): it refuses to tap anything that pays, buys or subscribes, stops on
  card or PIN screens, and asks for a spoken "yes" before anything that sends, posts, deletes or calls. Tapping the
  mic button while it's working stops it before its next action.

## Layout

| Path | What |
|---|---|
| `core/` | Pure Kotlin, unit tested: Sico-GUI prompts and action parser, fast-path router, app and node matching, safety policy |
| `app/` | Android app: accessibility service, floating mic button, model client, agent loop, setup screen |
| `scripts/` | Build llama.cpp for the NPU, prepare the model, start the server on the phone |

## Setup

You need a Mac or Linux computer with Docker, git, cmake, curl, adb and Android Studio.

1. **Phone:** Settings > About phone > Software information > tap *Build number* 7 times. Then Settings >
   Developer options > turn on *USB debugging*. Plug in and accept the prompt. `adb devices` should list it.
2. **Model and runtime:** `scripts/setup_phone.sh` builds llama.cpp with the Hexagon NPU backend, downloads
   Sico-GUI-4B (f16 and vision projector), quantises it to Q4_0 and pushes everything to `/data/local/tmp`.
   About 8.5 GB download, about 3.3 GB on the phone.
3. **Start the server:** `scripts/start_server.sh`. It keeps running after you unplug, until the phone restarts.
   Use `FOREGROUND=1 scripts/start_server.sh` to see errors.
4. *(Optional)* `scripts/try_harness.sh "Open the Camera app"` drives the phone from your computer with
   Microsoft's own harness. If this works, the model side is good.
5. **App:** open this folder in Android Studio and run the `app` configuration on the phone. In the app:
   turn on *SkyFold voice control* in Accessibility settings, allow the microphone, and tap *Check model server*.
6. Tap the floating blue mic and speak.

## Speed

`scripts/bench.sh "Open the first restaurant"` times one model step on the phone with whatever is on screen:
image and prompt time, generation time and tokens per second, with thinking off and on, at two screenshot sizes.
`scripts/bench.sh --devices …` repeats it with the image encoder on the default device, the NPU (`HTP0`) and the GPU.
The app's *Recent activity* list shows the same breakdown for every real step.

Thinking is off by default: on the phone a thinking step can produce over 1,000 tokens.

## Testing

```
gradle -Pskyfold.coreOnly=true :core:test   # core logic, no Android SDK needed
```

## Status and known gaps

- `core/` is tested. `app/` and `scripts/` were written without a phone or Android SDK to hand, so expect some
  first-run fixes.
- **Vision encoder placement is unverified.** The language model runs on the NPU; whether the image encoder does too
  depends on llama.cpp's multimodal support for Hexagon. Try `VISION_DEVICE=HTP0` or `VISION_DEVICE=GPUOpenCL` with
  `start_server.sh` and compare step times in `adb logcat -s SkyFold`.
- **Speech:** v1 uses Android's on-device recogniser. The original build used FluidVoice's Fluid Speech Pro
  (~0.1 s per command). See `docs/SPEECH.md` for swapping it in.
- The server is started from `adb shell`, so it has to be restarted after a reboot. Bundling it into the app is a
  later step.
- Use a test account while trying this out: on-screen text can try to steer any GUI agent.

## Credits

Prompt text in `core/src/main/kotlin/ai/skyfold/core/Prompts.kt` comes from Microsoft's
[Sico](https://github.com/microsoft/Sico) harness (MIT licence). Inference by [llama.cpp](https://github.com/ggml-org/llama.cpp).
