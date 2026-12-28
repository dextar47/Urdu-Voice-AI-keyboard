# Offline Urdu AI Voice Keyboard (اردو آواز کی بورڈ)

A 100% offline, on-device AI voice keyboard (IME) for Urdu speech-to-text on Android — powered by [TelegramMessenger/TinyASR](https://huggingface.co/TelegramMessenger/TinyASR) (`hi-mr-ur.tzf.gz`) and [dkaraush/tinyasr](https://github.com/dkaraush/tinyasr). Works completely without internet with zero audio ever leaving your device.

## Features

- **100% Offline Urdu Speech-to-Text**: Runs TinyASR's INT4 quantized `hi-mr-ur` model (~30.4 MiB) + Silero VAD completely on-device via a native Rust JNI library (`libtinyasr_jni.so`, arm64-v8a).
- **Voice-First Keyboard UI**: Large tap-to-speak mic button with live audio-level pulse ring, real-time RTL Urdu preview, Urdu punctuation keys (`۔`, `،`, `؟`, `!`), one-tap undo for the last dictation, hold-to-repeat backspace, space, Enter/Send, and one-tap switch back to your regular keyboard.
- **Automatic Stop on Silence**: Uses TinyASR's built-in Silero VAD and end-of-turn (EOU) detection to finalize and stop listening automatically when you finish speaking.
- **Android Big-Core Pinning**: Pins the inference worker thread to the phone's high-capacity CPU cores for fast, low-latency transcription.

## Project Structure

- `third_party/tinyasr/` — Upstream `dkaraush/tinyasr` Rust engine and Urdu/VAD model files (`models/hi-mr-ur.tzf.gz`, `models/silero_vad.onnx.gz`)
- `native/tinyasr-jni/` — Minimal Rust `cdylib` JNI bridge compiled for `aarch64-linux-android`
- `android/` — Kotlin + Jetpack Compose setup/test app and Android `InputMethodService` (`UrduVoiceImeService`)

## Building from Source

The quantized Urdu model (`hi-mr-ur.tzf.gz`), Silero VAD (`silero_vad.onnx.gz`), and prebuilt `libtinyasr_jni.so` libraries (`arm64-v8a`, `armeabi-v7a`, `x86_64`) are already included in `android/app/src/main/`.

### 1. Build the Android APK (Quick Start)

```bash
cd android
./gradlew assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

### 2. Rebuild the Native Rust Libraries (Optional)

Copy `native/tinyasr-jni/.cargo/config.toml.example` to `native/tinyasr-jni/.cargo/config.toml`, set your Android NDK path, then run:

```bash
rustup target add aarch64-linux-android armv7-linux-androideabi x86_64-linux-android
cd native/tinyasr-jni
cargo build --release --target aarch64-linux-android
cargo build --release --target armv7-linux-androideabi
cargo build --release --target x86_64-linux-android
cp target/aarch64-linux-android/release/libtinyasr_jni.so ../../android/app/src/main/jniLibs/arm64-v8a/
cp target/armv7-linux-androideabi/release/libtinyasr_jni.so ../../android/app/src/main/jniLibs/armeabi-v7a/
cp target/x86_64-linux-android/release/libtinyasr_jni.so ../../android/app/src/main/jniLibs/x86_64/
```

## License

This project is licensed under the **GNU General Public License v3.0 or later (GPL-3.0-or-later)** — see [LICENSE](LICENSE).

- Speech recognition engine & Urdu weights: [dkaraush/tinyasr](https://github.com/dkaraush/tinyasr) / [TelegramMessenger/TinyASR](https://huggingface.co/TelegramMessenger/TinyASR) (GPL-3.0-or-later)
- Voice Activity Detection: [Silero VAD](https://github.com/snakers4/silero-vad) (MIT)
