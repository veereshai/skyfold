# Swapping in Fluid Speech Pro

The app reads speech through the `SpeechInput` interface (`app/src/main/java/ai/skyfold/app/Voice.kt`).
SkyFold records the microphone itself (`Sound.kt`, 16 kHz mono 16-bit) and passes the sound to the recogniser, so step 2
below is partly done.
v1 uses Android's on-device recogniser. To match the original build, implement `SpeechInput` with
[Fluid Speech Pro (LiteRT)](https://huggingface.co/litert-community/fluid-speech-pro):

1. Use the CPU file set first (int8 encoders, mel, decoder, about 1.95 GB). The original build ran speech on the CPU
   so the NPU stays free for the GUI model. The 10 s encoder window is enough for commands.
2. Record 16 kHz mono 16-bit PCM with `AudioRecord`, stop on ~600 ms of silence.
3. Run mel → encoder → TDT decoder with the LiteRT runtime (`com.google.ai.edge.litert`), following the model card's
   `transcribe.py` and `ultra_asr_runner_p`, then turn token ids into text with the bundled tokenizer.
4. Push the model files to the app's files dir (they're too big to ship inside the APK).

Model files are CC BY 4.0 (credit FluidVoice-Labs).

## Testing speech without the microphone

Put 16 kHz mono 16-bit recordings named `hear1.wav`, `hear2.wav`, … in `/sdcard/Android/data/ai.skyfold.app/files/`, then
type `debug hear` in the test box on the setup screen. SkyFold takes one command from each, in order, then hears silence.
