# Speed, accuracy, heat and memory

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

`scripts/try_harness.sh "Open the Camera app"` drives the phone from your computer with Microsoft's own harness, to check the
model without the app. In WSL it needs mirrored networking mode, because it can't use Windows' `curl.exe` like the other scripts.
