# Setting up SkyFold

This guide takes you from nothing to a phone you can talk to. Set aside an afternoon: most of it is waiting for downloads
and builds. You do steps 1 to 7 once. After that, only the model server has to be started again when the phone restarts.

- [What you need](#what-you-need)
- [1. Prepare the computer](#1-prepare-the-computer)
- [2. Prepare the phone](#2-prepare-the-phone)
- [3. Get the code](#3-get-the-code)
- [4. Build the model server and copy the model to the phone](#4-build-the-model-server-and-copy-the-model-to-the-phone)
- [5. Tune and start the model server](#5-tune-and-start-the-model-server)
- [6. Install the app](#6-install-the-app)
- [7. First run](#7-first-run)
- [Everyday use](#everyday-use)
- [Troubleshooting](#troubleshooting)
- [Other phones](#other-phones)
- [Removing SkyFold](#removing-skyfold)

> **Read this first.** SkyFold taps and types on your phone for you, and a small model decides where. It will get things
> wrong. It refuses payments and asks before it sends, posts, deletes or calls, but those checks go by the words on the
> screen and can miss something. A web page or a message can also contain text that tries to steer it. Watch it while it
> works, and don't try it on a phone or account where a wrong tap would really hurt. Microsoft says the same about the
> [model](https://huggingface.co/microsoft/Sico-GUI-4B): use it with someone watching, away from sensitive accounts.

## What you need

| | |
|---|---|
| **Phone** | A Galaxy Z Fold 8 (Snapdragon 8 Elite Gen 5). It's the only phone SkyFold has been tested on, with Android 17 and One UI 9. For anything else, see [Other phones](#other-phones) |
| **Space on the phone** | About 3 GB of storage. While the model is loaded it also takes about 5 GB of memory, so Android may close apps in the background |
| **Computer** | Windows 11 with WSL is what we use. Linux and Mac should work with the same scripts, but nobody has reported back yet |
| **Space on the computer** | About 25 GB: 9 GB of model downloads, 2.5 GB for the smaller copy, 2 GB for llama.cpp, and the rest for Docker and Android Studio |
| **Cable** | A USB cable that carries data, not only power |

You don't need root, an account or an API key.

## 1. Prepare the computer

### Windows

The model server is built in WSL (Linux inside Windows), and the app in Windows itself.

1. **WSL:** open PowerShell as administrator, run `wsl --install -d Ubuntu-24.04`, restart if it asks, and choose a user name
   and password in the Ubuntu window that opens.
2. **Android Studio:** install it from [developer.android.com/studio](https://developer.android.com/studio) and open it once,
   so it installs the Android SDK.
3. **Docker Desktop:** install it from [docker.com](https://www.docker.com/products/docker-desktop/) and start it. In its
   Settings > Resources > WSL integration, turn on your Ubuntu.
4. **Tools in Ubuntu:** in the Ubuntu window, run

   ```bash
   sudo apt update && sudo apt install -y git cmake build-essential curl python3-venv
   ```

`adb`, the program that talks to the phone, comes with Android Studio. Step 3 makes it available in Ubuntu.

### Linux (Ubuntu or Debian)

```bash
sudo apt update && sudo apt install -y git cmake build-essential curl python3-venv adb docker.io
sudo usermod -aG docker "$USER"    # then log out and in again, so you may use Docker
```

Install [Android Studio](https://developer.android.com/studio) too, and open it once.

### Mac

```bash
xcode-select --install
brew install git cmake
brew install --cask android-platform-tools
```

Install [Docker Desktop](https://www.docker.com/products/docker-desktop/) and
[Android Studio](https://developer.android.com/studio), and open each once. On a Mac with an Apple chip, Docker has to emulate the build tools, so the build
in step 4 is slower.

## 2. Prepare the phone

1. **Turn off Auto Blocker,** because it blocks commands from a computer: Settings > Security and privacy > Auto Blocker.
2. If you use Google's *Advanced Protection*, turn it off. On Android 17 it lets only certified accessibility tools use the
   accessibility service, and SkyFold isn't one.
3. **Turn on Developer options:** Settings > About phone > Software information, then tap *Build number* 7 times.
4. **Turn on USB debugging:** Settings > Developer options > *USB debugging*.
5. Plug the phone into the computer, unlock it, and allow USB debugging when it asks.

Auto Blocker and Advanced Protection keep out harmful apps, and USB debugging lets a computer control the phone. Turn them back
to how they were when you no longer use SkyFold, and only allow USB debugging for your own computer.

## 3. Get the code

**On Windows** you need two copies: one in Ubuntu for the scripts and one in Windows for the app. In the Ubuntu window:

```bash
cd ~ && git clone https://github.com/veereshai/skyfold && cd skyfold
scripts/install_wsl_adb.sh     # makes Windows' adb work in Ubuntu
```

In PowerShell (install [Git for Windows](https://git-scm.com/download/win) first if `git` isn't found):

```powershell
git clone https://github.com/veereshai/skyfold C:\src\skyfold
```

**On Linux or a Mac** one copy is enough:

```bash
cd ~ && git clone https://github.com/veereshai/skyfold && cd skyfold
```

**Check** (on Windows, in the Ubuntu window): `adb devices` lists your phone with the word `device` after it. If it says `unauthorized`, unlock the phone and allow
USB debugging. If the list is empty, see [Troubleshooting](#troubleshooting).

## 4. Build the model server and copy the model to the phone

In the `skyfold` folder (on Windows, the one in Ubuntu), with Docker running and the phone plugged in:

```bash
scripts/setup_phone.sh
```

It does four things and says which one it's doing:

1. gets [llama.cpp](https://github.com/ggml-org/llama.cpp), at the version SkyFold was tested with,
2. builds it for the phone's NPU, in Docker,
3. downloads Microsoft's [Sico-GUI-4B](https://huggingface.co/microsoft/Sico-GUI-4B) (about 8.8 GB) and makes a smaller copy,
4. copies the server and the model to `/data/local/tmp` on the phone (about 3 GB).

If something interrupts it, run it again. Finished parts are kept, and a download goes on where it stopped.

**Check:** the last line says `Done`. To save space, you can delete `models/Sico-GUI-4B.f16.gguf` now.

## 5. Tune and start the model server

```bash
scripts/tune.sh
```

It tries a few settings, about a minute each. For each one it shows the model a drawn phone screen and checks that it taps the
right things. It keeps the fastest setting that gets them right, and leaves the server running with it.

**Check:** a line starts with `Best:`, and the last one says `Model server is up on the phone.` On our Fold 8, everything on the NPU was fastest, at about 2.5 seconds
per step.

If you'd rather skip the tests, `scripts/start_server.sh` starts the server with the settings that worked best on our Fold 8.

You can unplug the phone afterwards. The server keeps running until the phone restarts.

## 6. Install the app

**With Android Studio:** choose *Open* and pick the `skyfold` folder (on Windows, `C:\src\skyfold`). Wait until it has finished
loading the project, choose your phone at the top, and press the green *Run* button.

**From the command line, on Windows (PowerShell):**

```powershell
cd C:\src\skyfold
$env:JAVA_HOME = "C:\Program Files\Android\Android Studio\jbr"    # Android Studio's own Java
$env:ANDROID_HOME = "$env:LOCALAPPDATA\Android\Sdk"
.\gradlew.bat :app:assembleDebug        # the first time, this downloads Gradle and some libraries
& "$env:ANDROID_HOME\platform-tools\adb.exe" install -r app\build\outputs\apk\debug\app-debug.apk
```

If you installed Android Studio in another folder, use the `jbr` folder inside it for `JAVA_HOME`. If more than one Android device is
plugged in, name the phone by the number that `adb devices` shows: `adb.exe" -s <number> install -r …`.

**From the command line, on Linux or a Mac** (Java 17 or 21, and `ANDROID_HOME` set to your Android SDK):

```bash
./gradlew :app:assembleDebug && adb install -r app/build/outputs/apk/debug/app-debug.apk
```

## 7. First run

Open **SkyFold** on the phone. Until it's set up, it opens its setup screen. Do these in order:

1. Tap **1. Turn on SkyFold in Accessibility settings**. Open *Installed apps*, choose *SkyFold voice control* and turn it on.
   Android warns that it can see and control the screen. That's how SkyFold works.
2. Go back and tap **2. Allow the microphone**.
3. Tap **3. Check model server**. It should say *Model server is up.*

**Check it by typing first.** Type a command in the box on the setup screen and tap *Run command*:

| Type | What should happen |
|---|---|
| `open maps` | Google Maps opens within a second |
| `where is bluetooth` | Settings opens, with a circle around Bluetooth |
| `what is the capital of japan` | A card with the answer. This one uses the model, so it takes a few seconds the first time |

**Then speak.** Go to the home screen and tap the SkyFold icon. A bar at the top says *Listening*. Say "Open Maps".

## Everyday use

**Start it** with any of these:

- **App icon:** tap SkyFold. Tapping it again ends it.
- **Side button:** Settings > Advanced features > Side button. Tap the words *Double press*, not the switch beside them, then the
  gear next to *Apps*, and choose SkyFold. If *Apps* isn't selected when you go back, select it. This replaces what double press does
  now, usually the camera.
- **Quick panel:** on the setup screen, tap *Add SkyFold to the quick panel*.
- **Digital assistant:** Settings > Advanced features > Side button > *Long press*, the gear next to *Digital assistant*, then
  the gear next to *Other apps*. This replaces Google or Gemini as your assistant.

**While it runs,** it listens for the next command after each one. Tap the bar to mute it, or to stop the command that's
running. Hold the bar to end, or say "stop". It also ends after 20 quiet seconds.

**When it asks** "Say yes to go ahead", say "yes". Anything else cancels.

**The setup screen** has the test box and a list of recent activity. Open it by holding the SkyFold icon and choosing
*SkyFold setup*.

**After the phone restarts,** plug it in and run `scripts/start_server.sh`. Commands like "Open Maps" work without the server,
but anything that needs the model says it can't reach it.

**To update,** run `git pull` in each copy of the code, then install the app again (step 6). Run `scripts/setup_phone.sh` and
`scripts/start_server.sh` too if the scripts changed.

## Troubleshooting

| What you see | What to do |
|---|---|
| `The Fold isn't connected` or an empty `adb devices` | Unlock the phone and look for the USB debugging question. Try another cable or port. Check that Auto Blocker is off |
| *USB debugging* is greyed out | Turn off Auto Blocker (step 2) |
| `Docker isn't running`, or `docker` isn't found | Start Docker. On Windows, also check that Docker Desktop's WSL integration is on for Ubuntu (step 1) |
| In WSL, `adb push` says there's no such file | Run `scripts/install_wsl_adb.sh`. Windows' adb can't read Ubuntu's folders without it |
| The build stops with `Killed` | The computer ran out of memory. Close other programs. On Windows, you can also give WSL more memory in [`.wslconfig`](https://learn.microsoft.com/windows/wsl/wsl-config) |
| Gradle complains about the Java version | Set `JAVA_HOME` to Android Studio's `jbr` folder, as in step 6. It needs Java 17 or 21 |
| Gradle can't find SDK platform 36, or mentions licences | In Android Studio, open Tools > SDK Manager and install *Android 16 (API level 36)* |
| `Server didn't come up` | The lines after it say why. `FOREGROUND=1 scripts/start_server.sh` shows everything as it happens |
| *I can't reach the model* | The server isn't running, usually because the phone restarted. Run `scripts/start_server.sh` |
| *The model isn't reading the screen correctly* | Run `scripts/tune.sh`. SkyFold won't let the model tap until it passes a small test |
| Taps land in the wrong place | Run `scripts/tune.sh`. If it doesn't help, try `VISION_DEVICE=none scripts/start_server.sh` (slower) |
| *Your phone is too hot* or *almost out of memory* | Wait a few minutes. Model steps are hard work for the phone |
| *No sound is coming from the microphone* | Check *Mic access* in the quick panel, and close other apps that are recording |
| *Offline speech for your language isn't on this phone yet* | Android downloads speech for each language separately. Look for offline languages in your keyboard's voice typing settings. We haven't run into this one ourselves |
| It stopped reacting after an update | Check that *SkyFold voice control* is still on in Settings > Accessibility > Installed apps |

**Reporting a problem:** the *Recent activity* list on the setup screen usually shows what happened. It contains what you said and
what was on the screen, so read it before you post it in an [issue](https://github.com/veereshai/skyfold/issues).

## Other phones

SkyFold has only been tested on the Galaxy Z Fold 8. If you'd like to try another phone:

- **It needs a recent Snapdragon chip** for the NPU. The build includes libraries for Hexagon versions 73, 75, 79, 81 and 85.
  Whether the model runs correctly on yours is what `scripts/tune.sh` finds out.
- **It needs plenty of memory,** because the model takes about 5 GB while it's loaded.
- **Tell the scripts which phone to use.** They look for a Fold (`SM-F…`) and leave other devices alone. Set `PHONE_MODEL` to the
  start of your model number, with a star: `PHONE_MODEL='SM-S*' scripts/setup_phone.sh`. Set it for the other scripts too.
- **Android 13 or newer is best.** On Android 12, the phone's speech service opens the microphone itself and beeps.
- **On-device speech:** a phone that doesn't have it falls back to its normal speech service, which may use the internet.
- **Settings pages** are looked up by Samsung's menu names in English. On other phones and in other languages, commands like
  "Where is Bluetooth?" may fall back to the model.

If it works, or doesn't, please [say so in an issue](https://github.com/veereshai/skyfold/issues), with your phone and the output of
`scripts/tune.sh`.

## Removing SkyFold

```bash
scripts/stop_server.sh
adb shell rm -rf /data/local/tmp/llama.cpp /data/local/tmp/gguf '/data/local/tmp/skyfold-*'
adb uninstall ai.skyfold.app
```

Then turn off *USB debugging* and turn *Auto Blocker* back on. If you gave SkyFold the side button, set that back too. On the computer,
delete the `skyfold` folders.
