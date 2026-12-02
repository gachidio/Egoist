# Egoist

[Русская версия](README.ru.md)

<p align="center">
  <img src="app/src/main/res/drawable-nodpi/stirner_portrait.png" width="180" alt="Portrait of Max Stirner (Friedrich Engels, 1892)" />
</p>

A completely unnecessary offline Android app that triggers a Max Stirner edit whenever someone says «нет».

## Purpose

Egoist does one thing: once explicitly activated, it listens locally through the device microphone for the Russian word **«нет»** (*no*)—spoken alone or inside a sentence—and immediately launches a fullscreen looping video edit accompanied by a soundtrack through the phone speaker. When the soundtrack finishes, playback ends and Egoist returns to listening.

> **Warning — Loud audio and consent:** Activate microphone monitoring around other people only with their knowledge and consent. Triggered playback can start abruptly and loudly through the phone speaker.

## Features

- **Offline neural keyword recognition:** Runs Silero VAD v4, a frozen INT8 Russian Zipformer2 shared encoder, a greedy Transducer decoder, and a compact Multi-Scale Dilated Conv1D KWS head locally via ONNX Runtime.
- **Natural speech & confusable protection:** Handles ordinary, questioning, sarcastic, whispered, loud, pitched, prolonged, and interrupted («не-е-е-ет») pronunciations while rejecting isolated «не», «нету», «интернет», «монета», «планета», «не знаю», «мне», «лет», «где», and «да».
- **Low-latency non-blocking pipeline:** 32 ms capture frames on a dedicated audio-priority thread, adaptive early VAD endpointing, and pre-initialized player resources.
- **Background operation:** Runs as an explicit foreground service across the home screen, other apps, and locked or screen-off states, with persistent notification controls (**Stop edit** and **Deactivate**).
- **Independent video and soundtrack:** Muted fullscreen video loops continuously with center-crop cover scaling while the soundtrack plays once and controls session duration. Turning on the screen mid-playback aligns the video to `audioPositionMs % videoDurationMs`.
- **Speaker verification & headphone safety:** Audio starts muted and unmutes only after exclusive built-in speaker routing is verified, preventing accidental loud playback into wired or Bluetooth headphones. Restores previous media volume if untouched during playback.
- **Custom media & bilingual UI:** Replace the video edit and soundtrack independently in **Settings**; switch interface language between Russian and English; track or reset the activation counter.

## Requirements

- **Android:** 10 or newer (`minSdk 29`, `targetSdk 36` / Android 16)
- **Architecture:** `arm64-v8a` for prebuilt release APKs (`armeabi-v7a`, `x86`, and `x86_64` supported when building from source)

## Download & Installation

Download the latest ARM64 APK (`Egoist-v1.2.2-public-arm64.apk`) from [**GitHub Releases**](https://github.com/gachidio/Egoist/releases/latest).

The public release APK bundles redistribution-safe demonstration media (a 5-second monochrome animation using Friedrich Engels's 1892 public-domain sketch of Max Stirner and an original 18.25-second synthesized soundtrack). You can import your own video edit and soundtrack directly in **Settings** after installation.

1. Open the downloaded `.apk` file on your Android device and allow installation from your file manager or browser if prompted, or install over USB debugging with ADB:

   ```bash
   adb install -r Egoist-v1.2.2-public-arm64.apk
   ```

2. Note on signing keys: switching between the GitHub release APK and a locally built APK requires uninstalling the existing copy first if their signing certificates differ.

## Permissions & Background Operation

- **Microphone (`RECORD_AUDIO`) — Required:** Used strictly while Egoist is activated to detect «нет». Android requires starting microphone foreground services from the visible app (**Activate**).
- **Notifications (`POST_NOTIFICATIONS`) — Recommended:** Displays the persistent listening/playing status alongside Android's microphone privacy indicator and provides **Stop edit** and **Deactivate** actions.
- **Display over other apps (`SYSTEM_ALERT_WINDOW`) — Optional:** Allows Egoist to open the fullscreen video edit when minimized or while another app is in the foreground. If this permission is off or Android blocks background activity launch, soundtrack playback and notification controls still work, and the video appears if the app or screen becomes available while playing.

Long-running background monitoring with the screen off or after swiping the activity from Recents depends on Android system policies and device firmware. Force-stopping the app or rebooting the phone turns monitoring off until you open Egoist and press **Activate** again.

### Xiaomi, Redmi, and POCO (HyperOS)

- If monitoring stops after locking the screen, open Egoist's system **App info -> Battery** settings and select **No restrictions** where available.
- If the soundtrack plays on trigger but the fullscreen video does not appear over other apps or the lock screen, enable **Display over other apps** and HyperOS background/lock-screen pop-up permissions in **App info -> Other permissions**.

## Replacing Media

### On the phone (recommended)

Open **Settings** in Egoist and tap **Change edit** (MP4 or WebM) or **Change soundtrack** (MP3, AAC/M4A, OGG, FLAC, or WAV). Egoist validates hardware decoder support and copies the selected file into private offline app storage. Tap **Restore default edit** or **Restore default soundtrack** at any time to revert either track independently.

### At build time (optional personal build)

Place custom files in the git-ignored `media-input/` directory at the project root and pass `-PegoistLocalMedia=true` to Gradle:

```text
media-input/
    stirner_edit.mp4
    stirner_music.mp3
    stirner_portrait.png
```

## Offline Recognition & Privacy

- Egoist requests **no network permissions** (`INTERNET` and `ACCESS_NETWORK_STATE` are absent from the merged manifest).
- On first activation, the bundled model archive (`assets/egoist-kws-ru-v1.zip.xz`) is extracted into private app storage offline.
- Microphone audio is processed in RAM, zeroed immediately after segment evaluation, and never written to disk. Neither conversations nor recognized transcripts are stored.

## Building from Source

### Prerequisites

- **JDK 17** or newer (JDK 21 recommended when running desktop ONNX Runtime unit tests on Windows)
- **Android SDK Platform 36**, **Build-Tools 35.0.0+**, and **Platform-Tools**
- Set `ANDROID_HOME` or create `local.properties` in the repository root with `sdk.dir=/path/to/Android/Sdk`

The complete production model bundle (`app/src/main/assets/egoist-kws-ru-v1.zip.xz`, 20.42 MiB) is included in the repository, so clean clones build reproducibly without external model downloads.

### Commands

Run debug build, unit tests, and lint:

```bash
./gradlew :app:assembleDebug :app:testDebugUnitTest :app:lintDebug
```

Build the minified ARM64 release APK (with R8 and demonstration media):

```bash
./gradlew :app:assembleRelease :app:lintRelease -PegoistAbi=arm64-v8a
```

On Windows PowerShell, use `.\gradlew.bat` instead of `./gradlew`. Output APKs are written under `app/build/outputs/apk/`.

## Known Limitations

- Whispered, heavily slurred, or noisy overlapping speech can still miss activations, and acoustically close Russian words in fast or noisy speech can occasionally cause false activations.
- Aggressive OEM battery savers may suspend background foreground services unless exempted in system settings.
- When headphones or Bluetooth audio devices are connected and Android cannot verify exclusive built-in speaker output, Egoist intentionally keeps audio muted rather than risking loud output into headphones.

## Credits

- **Original Max Stirner edit:** `pheo0907` (not bundled in the public APK; custom media can be selected in **Settings**)
- **Co-authors:** ChatGPT and Gemini

## Licenses

- Original Egoist source code and bundled demonstration media are released under the [MIT License](LICENSE).
- The bundled Max Stirner portrait is derived from Friedrich Engels's 1892 sketch ([public domain](https://commons.wikimedia.org/wiki/File:Friedrich_Engels_-_Max_Stirner_%281892%29_V02-1.2_raw.jpg)).
- Bundled speech models and runtime libraries retain their respective licenses: ONNX Runtime (`MIT`), Silero VAD v4 (`MIT`), Small Zipformer2 Russian (`Apache-2.0`), and the Egoist KWS head trained on the MLCommons Multilingual Spoken Words Corpus (`CC BY 4.0` attribution). See [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md) and `app/src/main/assets/licenses/` for complete notices.
