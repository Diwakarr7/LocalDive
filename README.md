# LocalDive

A **local-first, zero-subscription Skydive alternative for Android** powered by a **high-efficiency Rust core (`liblocaldive_core.so`)**, a **thin Kotlin/Jetpack Compose shell**, and **Google AI Edge LiteRT-LM** (with optional OpenAI-compatible LAN server offload for Ollama / LM Studio / `llama.cpp`).

Tuned specifically for **OnePlus Pad 3 (Snapdragon 8 Elite / SM8750, 12–16 GB RAM, 13.2" 3.4K display)** — works cleanly on any Android 11+ (`arm64-v8a`) device.

---

## Architecture

- **Rust core (`rust/src/`) — compiled to `arm64-v8a` with 16 KB page-size alignment:**
  - `ui_tree.rs` — prunes invisible/zero-area/off-screen nodes, collapses overlapping duplicates, groups **Open Canvas split-screen** panes (`[L]` / `[R]`), sorts spatially, hashes screens (FNV-1a), detects visual ambiguity.
  - `diff.rs` — computes compact screen **deltas** (`DELTA:`) across consecutive turns (falls back to full screen on app change or >65% churn).
  - `fast_path.rs` — `<0.1 ms` zero-LLM command router (`go home`, `go back`, `scroll down`, `open <App>`).
  - `skill_cache.rs` — atomic JSON macro cache for zero-token replay of repeated safe workflows (never caches `Type`/secret actions).
  - `image_prep.rs` — SIMD-accelerated `fast_image_resize` (ARM NEON on Snapdragon 8 Elite Oryon cores) shrinking 3.4K captures to compact `768 px` JPEG.
  - `context.rs` — sliding-window prompt builder capped safely under ~2,048 tokens (avoids Adreno FP16 digit scrambling).
  - `protocol.rs` — compact system prompt + resilient JSON action parser (`<think>` & fence stripping, alias tolerance).
  - `safety.rs` — password/PIN/OTP hard block, risky-action & **UPI/banking/installer** confirmation gate, stuck-loop detector.
  - `lib.rs` — JNI exports for `com.localdive.app.core.NativeCore`.
- **Thin Kotlin OS shell (`app/src/main/java/com/localdive/app/`):**
  - `DiveAccessibilityService` — multi-window UI capture, gestures, global keys, app launching, `takeScreenshot()` (Android 11+), visual tap ripple.
  - `LiteRtModelProvider` — LiteRT-LM **GPU (OpenCL / Adreno 830) + MTP speculative decoding** with CPU fallback, `ThinkingConfig` OFF for low latency, `automaticToolCalling = false`, single-thread executor ownership, idle auto-unload.
  - `OpenAiLanProvider` — zero-dep OpenAI-compatible LAN client (Ollama / LM Studio / `llama.cpp`).
  - `ModelDownloader` — resumable Wi-Fi Hugging Face `.litertlm` downloader (plus SAF local file picker).
  - `FloatingBubbleService` — lightweight native-View draggable pill with offline `SpeechRecognizer`, text bar, Stop button, and inline Confirm/Block card.
  - `MainScreen` — adaptive two-pane Material 3 tablet UI with OxygenOS keep-alive deep links.

---

## Recommended Models (Free, No Subscription)

Download from [Hugging Face LiteRT Community](https://huggingface.co/litert-community) (or tap **Get** inside the app over Wi-Fi):

| Model | File | Size | Best For |
|---|---|---|---|
| **Gemma 4 E2B** *(recommended)* | `gemma-4-E2B-it.litertlm` | ~2.5 GB | Fastest multimodal (text + vision + audio) on Snapdragon 8 Elite |
| **Gemma 4 E4B** *(smart mode)* | `gemma-4-E4B-it.litertlm` | ~3.65 GB | Better reasoning; fits comfortably in 12–16 GB RAM |
| **Qwen3-0.6B** *(ultra-light)* | `Qwen3-0.6B.litertlm` | ~614 MB | Minimal RAM text-only fallback |

---

## Build Instructions

### Prerequisites
- JDK 17+
- Android SDK (API 36) + **Android NDK r28c (`28.2.13676358`)**
- Rust toolchain + target `aarch64-linux-android`

```bash
# 1. Install Android Rust target
rustup target add aarch64-linux-android

# 2. Run Rust core unit tests
cargo test --manifest-path rust/Cargo.toml

# 3. Cross-compile 16 KB aligned arm64-v8a .so into jniLibs/
./scripts/build_rust_android.sh

# 4. Build debug APK
gradle assembleDebug   # or ./gradlew assembleDebug
```

Output APK: `app/build/outputs/apk/debug/app-debug.apk`

---

## OnePlus Pad 3 / OxygenOS Setup Tips
1. Enable **Accessibility → Downloaded apps → LocalDive Screen Agent**.
2. Grant **Display over other apps** and **Microphone**.
3. Open **App info → Battery usage → Allow background activity** (and disable auto-optimize).
4. Lock **LocalDive** in Recents so OxygenOS doesn't kill the floating pill while automating apps.
5. Keep **MTP speculative decoding**, **UI-tree delta diffing**, and **Local skill cache** ON for minimum latency.
