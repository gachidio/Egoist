# Third-party notices

## Runtime dependencies

| Component | License | Upstream |
| --- | --- | --- |
| ONNX Runtime Android 1.32.0 (Microsoft) | MIT | [ONNX Runtime](https://github.com/microsoft/onnxruntime) |
| XZ for Java 1.12 | 0BSD | [XZ for Java](https://tukaani.org/xz/java.html) |
| AndroidX Core, Activity, Lifecycle, Compose, Material 3 and DataStore | Apache-2.0 | [AndroidX](https://github.com/androidx/androidx) |
| AndroidX Media3 and ExoPlayer | Apache-2.0 | [Media3](https://github.com/androidx/media) |
| Kotlin standard library | Apache-2.0 | [Kotlin](https://github.com/JetBrains/kotlin) |
| Kotlin Coroutines | Apache-2.0 | [kotlinx.coroutines](https://github.com/Kotlin/kotlinx.coroutines) |

## Bundled recognition assets (`egoist-kws-ru-v1.zip.xz`)

- **Small Zipformer2 Russian (`sherpa-onnx-small-zipformer-ru-2024-09-18`, INT8 ONNX)** by Alpha Cephei / k2-fsa (`icefall` / `sherpa-onnx`), **Apache-2.0**. Bundled components: `encoder.int8.onnx`, `decoder.int8.onnx`, `joiner.int8.onnx`, `tokens.txt`. [k2-fsa / sherpa-onnx](https://github.com/k2-fsa/sherpa-onnx), [license text](app/src/main/assets/licenses/Apache-2.0.txt)
- **Silero VAD v4 (`silero_vad.onnx`)** by Silero Team (`snakers4/silero-vad`, ONNX export by k2-fsa), **MIT**. [Silero VAD](https://github.com/snakers4/silero-vad), [license text](app/src/main/assets/licenses/MIT.txt)
- **Dedicated Multi-Scale Conv1D KWS Head (`kws_head.bin`)** trained for Egoist over frozen Zipformer2 Russian encoder embeddings using the Russian subset of **MLCommons Multilingual Spoken Words Corpus (MSWC)** (derived from Mozilla Common Voice, **CC BY 4.0**). Original training audio is not redistributed; attribution is provided in accordance with CC BY 4.0. [MLCommons MSWC](https://mlcommons.org/datasets/multilingual-spoken-words/), [license summary](app/src/main/assets/licenses/CC-BY-4.0.txt)

## Bundled media assets

- **Bundled video edit, soundtrack, and portrait** (`stirner_edit.mp4`, `stirner_music.mp3`, `stirner_portrait.jpg`) are included directly in the app resources; their respective authors and owners retain their rights. Original Max Stirner edit credit: `pheo0907`.

The APK contains the notices and license texts under `assets/licenses/`.
