# SkyFold

A voice agent that operates your Galaxy Z Fold 8 entirely on the phone: you talk, the phone uses itself.
No cloud API, and no screenshot ever leaves the device.

It rebuilds the setup Paolo Rosson showed on X ([demo](https://x.com/redp314/status/2133232180314669119),
[stack](https://x.com/redp314/status/2133233694177398815)). The code behind it isn't public, so this is a fresh build of the same idea.

> **This is an experiment.** SkyFold taps and types on your phone, and a small model decides where. It will make mistakes. Watch it
> while it works, and don't try it where a wrong tap would really hurt.

## Try it

You need a Galaxy Z Fold 8, a computer (Windows with WSL is tested, Linux and Mac should work), a USB cable, about 25 GB of space
on the computer, and an afternoon that's mostly waiting. You don't need root, an account or an API key.

**[Follow the setup guide](docs/SETUP.md).** On Windows, some steps run in WSL and some in Windows, so use the guide. On Linux or a Mac, once
your computer and phone are ready, it comes down to this:

```bash
git clone https://github.com/veereshai/skyfold && cd skyfold
scripts/setup_phone.sh                # builds llama.cpp for the NPU, gets the model, copies both to the phone
scripts/tune.sh                       # finds the best settings and starts the model server
./gradlew :app:assembleDebug          # or open the folder in Android Studio and press Run
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Then open SkyFold on the phone, turn on its accessibility service, allow the microphone, and say "Open Maps".

Have another Snapdragon phone? It hasn't been tried yet. See [Other phones](docs/SETUP.md#other-phones), and please
[tell us how it went](https://github.com/veereshai/skyfold/issues).

## Using it

Nothing of SkyFold stays on the screen until you start it, from the app icon, the side button, the quick panel or as the phone's
assistant. A bar at the top then says what it hears and does, and it listens for your next command after each one. Tap the bar to mute,
or to stop a command. Hold it to end, or say "stop". It also ends after 20 quiet seconds.

You can put it politely ("Can you open Maps?"), and it waits if you stop in the middle of a sentence.

## How it works

```
 mic ──► speech to text ──► fast-path router ──┬─► accessibility tree ──► tap / type / scroll   (no model, ~0.1–0.3 s)
        (on-device)                            │
                                               └─► screenshot ──► Sico-GUI-4B on the NPU ──► action ──► safety check ──► do it
                                                                  (llama.cpp Hexagon backend)              (loop until done)
```

- **Most commands never touch the model.** "Open Maps", "navigate to Denver", "tap settings", "search for ramen",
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
| `app/` | Android app: accessibility service, the bar and drawings on the screen, speech, model client, agent loop, setup screen |
| `scripts/` | Build llama.cpp for the NPU, prepare the model, start and tune the server on the phone |
| [`docs/SETUP.md`](docs/SETUP.md) | Setup from start to finish, troubleshooting, other phones, removing it |
| [`docs/TUNING.md`](docs/TUNING.md) | Measurements, and why the server settings are what they are |
| [`docs/SPEECH.md`](docs/SPEECH.md) | How it listens, swapping the speech model, testing speech with recordings |

## Testing

```bash
./gradlew -Pskyfold.coreOnly=true :core:test   # core logic, no Android SDK needed
```

## Status and known gaps

- **Tested on one phone,** a Galaxy Z Fold 8 with Android 17 and One UI 9, in English. Every command in the demo video worked there
  when typed, except posting on X, which was never tried. Only some of them have been tried by voice.
- **The model is small.** Shortcuts take about a second or less. Anything longer takes about 3 seconds per step and often fails in apps it
  doesn't know. "Go to the last call", for example, doesn't work yet.
- **The server has to be started again after the phone restarts,** from the computer, because it's started through `adb`. Bundling it into
  the app is a later step.
- **Speech** uses Android's on-device recogniser. The original build used FluidVoice's Fluid Speech Pro (about 0.1 s per command).
- **Safety checks go by the words on the screen,** so they can miss something. Text in an app or on a web page can also try to steer
  the model.

## Privacy

- Screenshots and commands go only to the model server on the phone itself, at `127.0.0.1`. Any app on the phone could reach that
  server too.
- Speech is recognised on the phone. A phone without on-device recognition falls back to its normal speech service, which may use the
  internet.
- The *Recent activity* list and the phone's own log contain what you said. The list is only kept in memory.

## Licence and credits

SkyFold is under the [MIT licence](LICENSE). It isn't connected to Samsung, Microsoft, OpenAI or Google.

- Idea and demo: [Paolo Rosson](https://x.com/redp314).
- Model: Microsoft's [Sico-GUI-4B](https://huggingface.co/microsoft/Sico-GUI-4B) (MIT), based on Qwen3.5-4B. The setup script downloads
  [mradermacher's GGUF files](https://huggingface.co/mradermacher/Sico-GUI-4B-GGUF).
- Prompt text in `core/src/main/kotlin/ai/skyfold/core/Prompts.kt`: Microsoft's [Sico](https://github.com/microsoft/Sico) harness
  (MIT), see [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).
- Inference: [llama.cpp](https://github.com/ggml-org/llama.cpp) (MIT).
