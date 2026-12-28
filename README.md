# SkyFold

A voice agent that operates your Galaxy Z Fold 8 entirely on the phone: you talk, the phone uses itself.
No cloud API, and no screenshot ever leaves the device.

It rebuilds the setup Paolo Rosson showed on X ([demo](https://x.com/redp314/status/2133232180314669119),
[stack](https://x.com/redp314/status/2133233694177398815)). The code behind it isn't public, so this is a fresh build of the same idea.

## How it works

```
 mic ──► speech to text ──► fast-path router ──┬─► accessibility tree ──► tap / type / scroll   (no model, ~0.1–0.3 s)
        (on-device)                            │
                                               └─► screenshot ──► Sico-GUI-4B on the NPU ──► action ──► safety check ──► do it
                                                                  (llama.cpp Hexagon backend)              (loop until done)
```

- **Most commands never touch the model.** "Open Maps", "navigate to Reston", "tap settings", "search for ramen",
  "scroll down", "go back" are handled straight from Android's accessibility tree (`core/…/CommandRouter.kt`).
- **Everything in the demo video has its own shortcut** and falls back to the model if that fails:

  | Say | What happens |
  |---|---|
  | "Where is NFC?" | Opens the right Settings page and circles it, with an arrow (`SettingsMap.kt`, `Hud.kt`). Samsung hides a few rows, like Airplane mode, from apps. For those the model points and SkyFold only draws |
  | "Show me the screen timeout setting" | Opens that page. Switches are only pointed at, never flipped |
  | "What Android version is this?" | Answers on a card at once. Also battery, storage, time and date |
  | "Search Google Maps for Indian restaurants near me" | Shows them in Maps. "Search YouTube for…" works for other apps |
  | "Open the first one", "Show me the photos", "Next" | Taps the first result (in Maps that can be a sponsored one), the thing with that name, or flicks to the next page. On a grid of photos, "Next" opens the first one |
  | "Which dish do you recommend?" | Answered from the words and the picture on the screen, without tapping anything |
  | "What is the capital of Japan?" | Answered from what the model knows, without the screen. It's a small model, so check facts that matter |
  | "Post on X saying…" | Writes the post, reads it back, and posts only after a spoken yes |

  A dot shows where each tap lands, and a green box shows what it's tapping. Drawings are hidden while a screenshot is
  taken, so the model never sees them.
- **The model only wakes up when needed.** Anything else ("find out how much storage WhatsApp uses") goes to
  Microsoft's [Sico-GUI-4B](https://huggingface.co/microsoft/Sico-GUI-4B), running in `llama-server` on the phone's NPU.
  It sees the screenshot and replies with one action at a time, using the exact prompt it was trained on. Answers appear
  on a card as they're written.
- **Warm prompt cache.** Agent steps are pinned to one server slot with `cache_prompt`, so the long system prompt is
  processed once and each step only pays for the new screenshot.
- **Every model step is one valid action.** A grammar (`core/…/ModelGrammar.kt`) stops the model from writing anything
  else. Because that would also turn garbage into a valid-looking tap, the app first gives the model a small eye test
  and won't let it act until it passes.
- **Follow-ups.** The last few finished commands (3 minutes) are passed along, so "now find parking there" works from context.
- **Screenshots, not video.** OpenAI's Skydive streams live video to a large cloud model. This reads one screenshot per
  step, because a 4B model on a phone needs seconds per look.
- **Safety rails** (`core/…/SafetyPolicy.kt`): it refuses to tap anything that pays, buys or subscribes, stops on
  card or PIN screens, and asks for a spoken "yes" before anything that orders, books, sends, posts, deletes, calls,
  installs, updates, resets or restarts, before going on to a website you didn't ask for, and before pressing Enter
  outside a search box. The model can't tap a switch unless the command asks to change something, and in
  Settings it also can't tap a spot that Android doesn't describe, since that may be a switch. Tapping the bar
  while it's working stops it before its next action. It won't start on a locked phone.

## Layout

| Path | What |
|---|---|
| `core/` | Pure Kotlin, unit tested: Sico-GUI prompts and action parser, fast-path router, app and node matching, safety policy |
| `app/` | Android app: accessibility service, the bar and drawings on the screen, model client, agent loop, setup screen |
| `scripts/` | Build llama.cpp for the NPU, prepare the model, start the server on the phone |

## Setup

You need a Mac or Linux computer with Docker, git, cmake, curl, adb and Android Studio.

1. **Phone:** Settings > About phone > Software information > tap *Build number* 7 times. Then Settings >
   Developer options > turn on *USB debugging*. Plug in and accept the prompt. `adb devices` should list it.
   The scripts only talk to a Fold (model `SM-F…`) and leave other Android devices alone. For another phone, set
   `PHONE_MODEL` or `ANDROID_SERIAL`.
2. **Model and runtime:** `scripts/setup_phone.sh` builds llama.cpp with the Hexagon NPU backend, downloads
   Sico-GUI-4B (f16 and vision projector), quantises it to Q4_0 and pushes everything to `/data/local/tmp`.
   About 8.5 GB download, about 3.3 GB on the phone.
3. **Tune and start the server:** `scripts/tune.sh`. It tries several NPU/CPU settings, checks that the model taps the
   right things on a drawn screen, saves the fastest correct one and starts the server with it. After a reboot,
   `scripts/start_server.sh` is enough. Use `FOREGROUND=1 scripts/start_server.sh` to see errors.
4. *(Optional)* `scripts/try_harness.sh "Open the Camera app"` drives the phone from your computer with
   Microsoft's own harness. If this works, the model side is good.
5. **App:** open this folder in Android Studio and run the `app` configuration on the phone. In the app:
   turn on *SkyFold voice control* in Accessibility settings, allow the microphone, and tap *Check model server*.
6. Start SkyFold and speak. Nothing of it stays on the screen while you aren't using it. Start it with any of these:
   - **Side button:** Settings > Advanced features > Side button > Double press, and choose SkyFold.
   - **Quick panel:** tap *Add SkyFold to the quick panel* on the setup screen.
   - **App icon:** tap SkyFold. Hold the icon for *SkyFold setup*, which has the test box and the log.
   - **Digital assistant:** choose SkyFold as the phone's assistant app, in place of Gemini or Bixby.

   A bar at the top says what it hears and does, and it listens for your next command after each one. Tap the bar to
   mute, or to stop a command. Hold it to end, or say "stop". It also ends after 20 quiet seconds. If you'd rather have
   a mic button on the screen all the time, turn that on in the setup screen.

## Speed and accuracy

- `scripts/tune.sh` finds the fastest settings that are also correct (add `--gpu` to try the GPU for images).
- `scripts/bench.sh "Open the first restaurant"` times one step on the phone's current screen and shows the model's answer.
  `scripts/bench.sh --sizes 'Tap "Display"' 'Tap "Battery"'` checks whether bigger screenshots aim better, and marks the
  taps on pictures in `captures/`.
- The app's *Recent activity* list shows the same timings for every real step.

Screenshots are sent at 1024 px on the long edge. On a dense Settings page, 768 px hit 3 of 5 rows (about 2.4 s per step),
1024 px hit all 5 (2.9 s) and 1280 px hit all 5 (3.9 s).

At 768 px on a Galaxy Z Fold 8, running everything on the NPU was fastest: about 2.5 s per step, against 7 to 9 s with images on the
CPU and 18 s on the CPU alone. All of them tapped the right things on the drawn test screen, 5 out of 5.

- **Heat and memory.** A long run of model steps once heated the Fold to 52 °C on the outside, and Android closed apps
  to free memory. So SkyFold stops the model when Android reports the phone as too hot or low on memory, the NPU runs in
  `balanced` power mode instead of llama.cpp's `burst`, the server doesn't keep old prompts in memory (`--cache-ram 0`),
  and after 3 minutes without a request the model leaves memory until the next one. Loaded, it takes about 5 GB, so
  Android may close background apps to make room. Change these with `POWER=` and
  `IDLE=` (see `scripts/start_server.sh`).
- **Keep `-ngl 99`**, which puts every model layer on the NPU. The NPU doesn't report its memory, so llama.cpp's automatic
  choice goes wrong: with it, the same model wrote nonsense, got no taps right and took 26 s per step.
- `GGML_HEXAGON_HOSTBUF=0` is a precaution. Others report that Qwen3.5-based models like Sico-GUI write garbage on this chip
  without it ([32994](https://github.com/ggml-org/llama.cpp/issues/32994)). On our Fold it made no difference to accuracy.
- The NPU can garble tall images on an older chip ([31104](https://github.com/ggml-org/llama.cpp/issues/31104)). If taps land
  in the wrong place, try `VISION_DEVICE=none scripts/start_server.sh`.

On Windows, run the scripts in WSL. If WSL uses Windows' `adb.exe`, they reach the phone's server through Windows' `curl.exe`.
`try_harness.sh` can't do that, so it needs WSL's mirrored networking mode.

## Testing

```
gradle -Pskyfold.coreOnly=true :core:test   # core logic, no Android SDK needed
```

## Status and known gaps

- `core/` is tested. `app/` and `scripts/` were written without a phone or Android SDK to hand, so expect some
  first-run fixes.
- **Speech:** v1 uses Android's on-device recogniser. The original build used FluidVoice's Fluid Speech Pro
  (~0.1 s per command). See `docs/SPEECH.md` for swapping it in.
- The server is started from `adb shell`, so it has to be restarted after a reboot. Bundling it into the app is a
  later step.
- Use a test account while trying this out: on-screen text can try to steer any GUI agent.

## Credits

Prompt text in `core/src/main/kotlin/ai/skyfold/core/Prompts.kt` comes from Microsoft's
[Sico](https://github.com/microsoft/Sico) harness (MIT licence). Inference by [llama.cpp](https://github.com/ggml-org/llama.cpp).
