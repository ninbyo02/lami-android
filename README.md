# LAMI Android

[日本語版 README](README_ja.md)

Android-first local AI assistant platform focused on Edge AI, LiteRT, on-device inference, Qualcomm NPU acceleration, expressive sprite characters, and future shareable AI personalities.

## Overview

LAMI (ラミィ) is an Android app project for building a local-first AI assistant experience on mobile devices. The project focuses on Android-native chat, on-device inference, Qualcomm NPU acceleration, expressive character UI, voice interaction, developer diagnostics, and future shareable AI personality formats.

LAMI supports remote connections to Ollama, Strata, Lemonade, LM Studio, and OpenAI-compatible servers alongside on-device LiteRT-LM and GenieX inference. Accelerator paths, including Qualcomm NPU, are experimental and depend on the build, model, and device.

Package name:

```text
io.github.ninbyo02.lami
```

## Project Scope

LAMI is not only an Ollama UI. The project is an Android-native local AI platform direction for experimenting with Edge AI workflows, local inference runtimes, character-oriented interaction, and mobile-first diagnostics.

## Features

Status reviewed on **2026-12-08** against main `6e9fcb7`, the merge commit of [PR #2773](https://github.com/ninbyo02/lami-android/pull/2773). **Implemented** means a user entry point and execution logic are present in the source; it does not certify every device, model, or server. **Experimental** identifies implemented candidates with additional runtime or validation requirements. **Not implemented / planned** identifies missing end-to-end capabilities.

### Implemented / Available

| Area | Implemented scope |
|---|---|
| Chat and history | Jetpack Compose chat, streaming display, Markdown/code blocks, attachments, Room-backed conversation storage, and chat-title search. |
| Remote models | Ollama, Strata, Lemonade, LM Studio, and OpenAI-compatible connections and model selection. Media and tool support depend on the selected server/model and capability checks. |
| Local-model controls | Model import/selection, backend routing, lifecycle management, inference statistics, and diagnostics. The inference runtimes below remain experimental. |
| Agent tools and skills | Bounded tool execution, web search, device time/weather tools, and scoped home-appliance control. Bundled `web-search`, `google-calendar`, and `device-motion` skills are loaded by the app. |
| Calendar | Confirmed creation of timed single events from Japanese text or on-device Japanese OCR, and queries against calendars synchronized to the device. |
| Device level | Accelerometer-based tilt/stability readings, continuous level measurement, spoken guidance, and silence while holding the center. |
| HTML | Download completed HTML to Downloads/LAMI and run it in an installed browser, including a local browser-player route for sensor APIs. |
| Codex on a PC | Optional authenticated bridge to an installed Codex CLI, using the selected Strata/Lemonade/Ollama service and model. Requires separate PC setup. |
| Voice input and output | Android on-device Japanese speech recognition when the device provides it, Android TTS, voice selection, and reply playback controls. |
| Sprites | State-based animation, persistent animation settings, and a PNG sprite editor under Settings → Debug tools. |
| Model checks | Persistent results for image, video-frame, video-audio-track, and tool-calling checks; the latest 50 entries per feature are retained. |

### Experimental

- LiteRT-LM local CPU/GPU inference, model-dependent image/audio/video input, held-engine reuse, and performance tuning.
- Qualcomm NPU inference, including a gated Conversation API route with asynchronous partial responses. Automatic routing can consider an eligible configured NPU model; a compatible build, native runtime, model, and device are still required.
- GenieX GGUF inference and streaming, with backend/model/device-specific requirements.
- Neural voices such as Qwen and Supertonic, streaming speech, pronunciation/prosody tuning, and accelerator-specific voice runtimes. Model assets and the matching runtime must be available.
- Independent ReazonSpeech/Sherpa ASR infrastructure. The current chat microphone path uses Android on-device recognition; this infrastructure is not the default chat recognizer.
- Broader model/tool interoperability and device compatibility. A successful capability probe is evidence for the tested configuration, not a guarantee for every request.

### Not Implemented / Planned

- A general persistent task/step/approval engine and long-term memory manager. Conversation history and specific caches already exist.
- ADK Kotlin runtime integration.
- Import and execution of arbitrary third-party skill packages.
- QR-based sprite/personality sharing and a package combining character images, animations, settings, and skills.
- Further contribution and release documentation.

### Google Calendar registration and queries

Attach an appointment image and send a Japanese request such as “この予約をGoogleカレンダーに登録して”, or use **＋ → カレンダーに登録**. Bundled on-device Japanese OCR extracts appointment details without requiring vision support from the selected chat model. Text-only requests also work. Review and correct the draft, grant calendar read/write permission, choose a writable synchronized Google calendar, and press **登録**.

For medical-facility names, the dialog shows a crop of the source image for confirmation. Conflicting OCR candidates are not silently accepted. Editing the facility name updates automatically derived title/location fields. Missing or ambiguous dates must be resolved before saving.

A request such as “8時45分から9時30分まで移動時間を入れてください。19日。” creates a 45-minute travel draft without requiring a location. A bare day such as “19日” resolves to the next occurrence on or after the device's current date, and the completed date is shown for review.

Saving uses Android's Calendar Provider, verifies the saved event by reading it back, and avoids duplicates with the same calendar, title, interval, and location. The app requests synchronization; this does not confirm completion of Google cloud synchronization. Creation currently supports timed single events. Existing-event editing/deletion and creation of recurring/all-day events are not provided by this flow.

Ask “今日の予定は？” or “来週の予定一覧” to read actual synchronized events directly into chat without model-generated calendar answers. Read-only Google calendars, all-day events, and recurring instances are included. Queries require read permission; at most 100 results are returned with a truncation notice. If Google Calendar was force-stopped, open it manually to restore its operation.

When TTS is enabled, calendar results and verified save receipts use the selected voice. Display-only sync/time-zone details are omitted from speech, and reopening the screen does not automatically replay old results. Supertonic's Japanese reading corrections affect speech without changing the displayed text.

### HTML download and browser execution

Completed HTML code blocks offer **ダウンロード** (Download), which saves a UTF-8 `.html` file under **Downloads → LAMI**, preserving inline CSS and JavaScript. In-progress code does not offer these actions. After saving, **保存ファイルを開く** opens the file through Android's app chooser.

**ブラウザで実行（センサー対応）** runs the current HTML through a loopback-only player in an installed browser; downloading first is not required. **センサー診断** opens the sensor diagnostics. Browser permissions, browser API support, and device sensors determine which sensor features work. Self-contained HTML can run offline; external libraries and APIs require their own connectivity and browser support. The player stops from its notification or after its session timeout; reopen it from LAMI to reload an expired page.

### Device level and spoken guidance

Use a Japanese request such as “水平器を開始して” for continuous accelerometer-based measurement. The panel shows tilt and stability, supports 3/5/10-second guidance intervals and 0.5/1/2-degree tolerances, and suppresses repeated speech while the center is held. Stop measurement from the panel. Angles are indicative measurements from the phone's sensor.

### Agent tools and Codex

The app implements specific tool workflows and a bounded appliance-control agent. Tool availability depends on configured services, permissions, model capability, and the workflow's confirmation rules. Bundled skill documents do not provide an arbitrary script or skill-package runtime.

With **CodexでPC作業** enabled, the PC bridge passes the selected Strata, Lemonade, or Ollama service/model to a private Codex app-server process. Turning it off returns requests to the normal inference connection. This is PC-side file editing and command execution through an installed Codex CLI; it requires the bridge endpoint/key and a service supporting the Responses API and tool calling. See [PC setup and constraints](tools/codex_bridge/README.md).

### Sprite editing and animation settings

Open **Sprite Editor** and **Sprite Settings** from **Settings → デバッグツール** (Debug tools). The editor supports PNG import, selection editing, copy/paste, undo/redo, palette and color adjustments, background removal, resizing, local saving, PNG export, and applying an edited image to the current sprite. Local Save and PNG Export are separate operations.

Sprite Settings provides per-state frame sequences, timing, insertion animations, previews, persistent settings, and JSON copying. These tools are implemented; QR sharing and a complete personality-sharing package remain planned.

## Model downloads and setup

See [model downloads and setup](docs/model-setup.md) for the pinned Nemotron GGUF/mmproj downloads, Japanese ASR, and the preparation status of the LAMI Supertonic 3 Light5 and Laya distributions. Hugging Face release materials for `takaX15` are in [distribution/huggingface](distribution/huggingface/README.md).

Import the Light5 base bundle and optional GPU/NPU data from **Settings → 音声・補助モデルの取り込み** using a folder or ZIP. Preview the imported voice before applying it to chat. The setup guide lists the device and runtime requirements. Laya model import is available only in Debug builds.

## PC tasks with Codex

LAMI can use Codex CLI on a Linux PC to edit files and run commands with a local model. The PC setup detects running inference servers such as Lemonade, Ollama, Strata, and YASAKANI. Scan its QR code in LAMI, then select and verify the backends you want to register together. [LAMI Codex setup guide (Japanese)](tools/codex_bridge/README.md#はじめてのセットアップ)

### SSH on the same LAN

HTTPS is the default. For an SSH connection at home, start the PC gateway with `serve --pair` and scan the displayed QR in **設定 → サーバー設定 → QRでPCを追加** (Settings → Server settings → Add PC by QR). Choose the services to register together. The same SSH connection carries traffic for the Codex bridge and the registered inference services. [PC setup and Android reconnection checks](tools/codex_bridge/README.md#同じ-lan-の-pc-を-ssh-で登録する)

## Current Focus

- LiteRT local inference experiments
- Android Edge AI workflows
- Sprite state system and character feedback
- Streaming UX for chat, local inference, and TTS
- Local inference diagnostics and runtime visibility
- Alignment of NPU/GPU/GenieX implementation, validation evidence, and distribution boundaries

## Why LAMI?

LAMI is built around these project directions:

- **Local-first:** prefer on-device or user-controlled inference paths where practical.
- **Android-first:** treat Android as the primary runtime, not a thin desktop-client companion.
- **Character-oriented UI:** keep expressive sprite characters and assistant personality as part of the product direction.
- **Experimental Edge AI direction:** explore LiteRT, MediaPipe-style local LLM APIs, tokenizer metrics, and mobile accelerator paths.
- **Privacy-conscious direction:** reduce unnecessary data movement by keeping local inference and diagnostics in scope.
- **Future AI personality sharing:** develop sprite/personality concepts that can eventually be shared between devices.

## Design Philosophy

LAMI favors small, understandable pieces over a single opaque AI feature. The project keeps Android-native UX, local-first workflows, character-oriented interaction, and Edge AI experimentation visible in the architecture. Offline-capable workflows, privacy-conscious behavior, expressive sprite characters, and shareable AI personalities are directions that guide the design, not claims that every workflow is finished today.

## Why Sprite Characters?

Sprite characters give LAMI a lightweight way to make assistant state readable on Android. They can express idle, thinking, speaking, error, and future personality states without requiring a heavy avatar stack. The goal is an emotionally readable interaction model that stays practical for mobile UI and can later support shareable sprite/personality formats.

## Edge AI / Local Inference

Local model selection and inference execution are implemented, while runtime compatibility and performance remain experimental. LiteRT-LM supports imported local models, conversation history, streaming UI, diagnostics, and model-dependent media routes. GenieX provides an additional GGUF route.

Automatic routing includes eligible configured NPU models when the build/runtime gates permit; generic inference tries GPU and then CPU. This does not make the ordinary Standard Release APK NPU-enabled. The gated NPU Conversation route implements asynchronous partial responses through `sendMessageAsync`; older diagnostic routes can still use finalized text and pseudo streaming.

Keep runtime implementation, a successful probe, and validation of the distributed APK separate. Existing SM8750 evidence does not establish support on every Snapdragon device.

## Verification Status

For main `6e9fcb7`, the December 6 [Android CI run](https://github.com/ninbyo02/lami-android/actions/runs/47610663340) passed Standard Debug and Standard Release unit tests, lint, and builds. [Tokenizer native CI](https://github.com/ninbyo02/lami-android/actions/runs/47610663359) also passed. These results were reviewed on 2026-12-08; this review did not rerun tests.

[PR #2773](https://github.com/ninbyo02/lami-android/pull/2773) separately reports 4,001 Standard Debug tests and 3,164 Standard Release tests, zero failures and six skips in each, plus additional local, emulator, and device checks. Those counts are PR-reported results, not an independent recount of successful-run XML artifacts.

The hosted CI debug APK is a non-NPU smoke artifact, and the normal Release packaging check expects NPU runtime packaging to be disabled. CI success does not establish device-specific inference performance, voice quality, or complete UI coverage.

## Non-Goals / Current Limitations

- Local CPU/GPU/NPU and GenieX compatibility depends on the model, native runtime, build variant, and device. Hardware acceleration remains experimental.
- Normal Standard Release builds do not enable the locally supplied QAIRT NPU runtime. Experimental builds and conditional Automatic routing must not be read as universal NPU support.
- Native partial-response streaming is implemented in the gated NPU Conversation route; coverage of every runtime, model, cancellation path, and device still needs validation.
- Android voice input requires a working on-device Japanese recognition service. Neural TTS models require separate compatible assets/runtime, and voice quality remains under evaluation.
- Remote models, web search, Codex PC execution, and cloud calendar synchronization require their configured connections; local-first does not mean every workflow is offline.
- Chat history, title search, and specific caches are available. General long-term memory and persistent autonomous task execution remain planned.
- Sprite editing is available under Debug tools. QR sharing and complete personality-package exchange are not implemented.
- LAMI is an evolving project, not a guarantee that every experimental path is production-ready.

## User-Facing Backends

| Backend | Status | Notes |
|---|---|---|
| Automatic | Implemented routing; runtime-dependent | Can select an eligible configured NPU model in a compatible enabled build. Generic inference tries GPU, then CPU. |
| CPU | Implemented / experimental local inference | Compatibility and speed depend on the model and runtime; also used by fallback paths. |
| GPU | Experimental | Explicit and Automatic routes exist. Check the selected model/device; source integration alone does not establish output quality or stability. |
| Qualcomm NPU | Experimental / build-gated | Conversation streaming and Standard-source integration exist. Ordinary Standard Release is not an NPU-enabled distribution. |
| GenieX | Experimental GGUF runtime | Model selection and CPU/GPU/NPU route selection exist, subject to backend, device, and model requirements. |
| Ollama / Strata / Lemonade / LM Studio / OpenAI-compatible | Implemented remote integrations | Require a configured server; media/tool support is checked per model and provider. |

## Architecture Overview

| Layer | Current implementation |
|---|---|
| Android UI | Compose chat, sprite editor/settings, voice controls, calendar/level/HTML workflows |
| Persistence | Room chat/message history, preferences, and per-feature diagnostic history |
| Inference | Remote providers, LiteRT-LM CPU/GPU routes, gated NPU Conversation route, GenieX |
| Tools | Bundled skills, scoped tool execution, appliance-control loop, optional PC Codex bridge |

These are existing components. A general persistent task engine, long-term memory manager, and ADK integration remain separate planned work.

## Architecture / Backends

### Remote backends

Ollama, Strata, Lemonade, LM Studio, and OpenAI-compatible servers are implemented connection choices. Model, media, and tool capabilities are provider-dependent. The optional Codex PC bridge reuses the selected supported service/model and needs its own authenticated PC connection.

### Local LiteRT-LM / MediaPipe backend

The repository contains model import/selection, Engine/Conversation integration, asynchronous response handling, retained-engine lifecycle control, media routing, and inference statistics. These are implemented paths with experimental model/device compatibility, not only future hooks or probes.

### Qualcomm NPU development path

The Standard source set includes an NPU Conversation candidate with native asynchronous partial responses. Build flags, model eligibility, and available native libraries control execution. Compatible experimental builds can include it in Automatic selection.

Recorded SM8750 validation includes isolated Custom Debug and explicitly enabled local Standard Debug/Release candidates. Normal Standard Release excludes the locally supplied QAIRT runtime. Broader device coverage, combined product/lifecycle validation, and distribution requirements remain distinct promotion gates.

See [NPU distribution and validation boundaries](docs/npu_release_boundary.md) for recorded artifacts and promotion requirements, and [the current Conversation route](app/src/main/java/io/github/ninbyo02/lami/ui/screens/home/NpuKotlinConversationProductRoute.kt) for implementation. The boundary document also describes older native-adapter routes; its older prompt-template/streaming descriptions must not be applied to every current route.

### GenieX local inference

GenieX provides an implemented experimental GGUF model/streaming path through the app's service. Model and backend selection depend on device/native-runtime compatibility. This is broader than a single fixed-model demo. [Runtime implementation](app/src/main/java/io/github/ninbyo02/lami/geniex/GenieXClient.kt)

### Voice and sprites

The current chat microphone uses Android's on-device Japanese recognizer. Android TTS and voice selection are implemented; Qwen/Supertonic and other neural runtime candidates remain conditional on their assets and validation. Sprite PNG editing and per-state animation configuration are available under Debug tools. QR sharing and complete personality packages remain planned.

## Platform Requirements

- Android 14 or later (`minSdk 34`)
- Compiled and targeted against Android 16 (`compileSdk 36`, `targetSdk 36`)
- Model servers and the Codex bridge default to HTTPS when the URL omits a scheme. HTTP with a connection key is limited to on-device loopback. Explicit HTTP without a key is available for direct connections to loopback, private LAN, link-local, and Tailscale-range addresses.
- CPU, GPU, and NPU availability still depends on the device, model, and runtime combination.

## Supported / Tested Devices

| Device | Status | Notes |
|---|---|---|
| Nubia Z70S Ultra | NPU development-preview validation device | SM8750 isolated Qualcomm NPU route validation |
| Android Emulator | UI / development testing | Not evidence of accelerator availability |

Device reports are welcome, especially for Android local inference, LiteRT / MediaPipe behavior, and accelerator diagnostics.

## Screenshots

These repository screenshots illustrate LAMI Android features. They have not been revalidated against every UI state of the reviewed main commit.

### Chat + Sprite UI

<img src="assets/screenshots/hero-chat.jpg" alt="Chat and sprite UI" width="360">

### Sprite State System

<img src="assets/screenshots/sprite-state.jpg" alt="Sprite state settings" width="360">

### Sprite Editor

<img src="assets/screenshots/sprite-editor.jpg" alt="Sprite editor" width="360">

### Streaming / TTS State

<img src="assets/screenshots/streaming-tts.jpg" alt="Streaming and TTS state" width="360">

### Local Inference Statistics

<img src="assets/screenshots/local-inference-stats.jpg" alt="Local inference statistics" width="360">

### LiteRT Experimental Flow

<img src="assets/screenshots/litert-experimental.jpg" alt="LiteRT experimental local inference flow" width="360">

Additional developer diagnostics screenshots are still welcome, especially views that show backend selection, local runtime details, or device compatibility checks without implying broad NPU support beyond the current SM8750 development-preview validation.

## Project Direction

- Android-native AI experience
- Local-first AI workflows
- Character + AI integration
- Edge AI and local inference experiments
- Shareable personality direction
- Developer diagnostics for mobile AI runtimes

## Future Directions

- Stabilize local inference, media input, and model/tool compatibility
- Validate the NPU Conversation/Automatic routes in intended distribution builds
- Expand NPU/GPU device coverage and streaming/lifecycle evidence
- Improve neural voice quality, latency, and independent local-ASR integration
- Build persistent task execution and long-term memory beyond chat history
- Extend sprite editing and character expressions
- Define personality packages and QR sharing

## Roadmap

- [ ] Review screenshots against the intended release build
- [x] Complete the isolated SM8750 NPU development milestone
- [x] Implement the gated NPU Conversation streaming route and conditional Automatic selection
- [ ] Complete NPU distribution promotion and combined product/lifecycle validation
- [ ] Expand NPU/GPU device validation
- [ ] Stabilize local inference and media/tool compatibility
- [x] Integrate Android on-device Japanese voice input
- [ ] Complete and validate the independent local-ASR runtime integration
- [x] Provide PNG sprite editing/export and per-state animation settings under Debug tools
- [x] Provide calendar registration/queries, level measurement, and HTML saving/browser execution
- [x] Integrate the optional PC Codex bridge for selected remote services/models
- [ ] Implement the general persistent task engine and long-term memory manager
- [ ] Add QR sprite/personality sharing and a complete personality package
- [ ] Prepare contribution and release guides

## Development

Use Android Studio or the repository's Gradle wrapper with **JDK 21 or newer**. CI uses JDK 21. The app's Java/Kotlin bytecode target remains 11; that is separate from the JDK used to run Gradle and tests.

Current configuration is defined in [app/build.gradle.kts](app/build.gradle.kts), [build.gradle.kts](build.gradle.kts), [the version catalog](gradle/libs.versions.toml), and [the wrapper properties](gradle/wrapper/gradle-wrapper.properties):

- Application ID: `io.github.ninbyo02.lami`
- Minimum SDK: 34
- Target SDK: 36
- Compile SDK: 36
- Android Build Tools: 36.0.0
- Gradle wrapper: 8.13; Android Gradle Plugin: 8.13.2; Kotlin: 2.3.0
- Gradle/test runtime: JDK 21 or newer (CI: 21)
- Java source/target compatibility and Kotlin JVM target: 11
- Android NDK: 28.2.13676358; CMake: 3.22 or newer; Ninja; Python: 3.11 or newer; Git; tar

The first build downloads pinned native sources, dependencies, and speech assets. Python 3.11 or newer is needed by the speech-asset preparation used during the app build.

Build the Standard Debug smoke APK from a clean checkout without the locally staged QAIRT JNI:

```bash
./gradlew -Plami.allowMissingQairt244Jni=true :app:assembleStandardDebug
```

This flag permits the missing local JNI input; it is not a universal NPU-disable switch. With no staged QAIRT JNI, this is the same non-NPU smoke shape used in hosted CI.

Run the Standard unit-test variants from the same clean checkout:

```bash
./gradlew -Plami.allowMissingQairt244Jni=true :app:testStandardDebugUnitTest :app:testStandardReleaseUnitTest
```

Build normal Standard Release outputs:

```bash
./gradlew :app:assembleStandardRelease :app:bundleStandardRelease
```

These are build/unit-test commands, not device tests. Normal Release leaves `lami.standardNpuRuntimeEnabled` at its default `false`. See [.github/workflows/ci.yml](.github/workflows/ci.yml) for the verified CI tasks and [NPU validation boundaries](docs/npu_release_boundary.md) before preparing a local NPU candidate.

The repository also contains the optional single-developer helper `update.sh`, which can update, build, install, test, and publish. Review its arguments before use. [Local update policy](docs/update_sh_local_workflow.md) explains that `./update.sh update` stops on a dirty worktree rather than creating an automatic WIP commit.

## Documentation

- [PC Codex bridge](tools/codex_bridge/README.md): selected-provider/model execution, PC requirements, connection setup, and test scope.
- [NPU release boundary](docs/npu_release_boundary.md): distribution gates and recorded validation artifacts; distinguish historical route descriptions from current source.
- [Current NPU Conversation implementation](app/src/main/java/io/github/ninbyo02/lami/ui/screens/home/NpuKotlinConversationProductRoute.kt): build gates, streaming, and lifecycle.
- [ADK Kotlin adoption assessment (Japanese)](docs/adk_kotlin_adoption_plan_ja.md): a dated design proposal, not a current implementation inventory.
- [Voice audition](docs/voice-audition.md): model assets and experimental voice work.
- [Local update policy](docs/update_sh_local_workflow.md)
- [UI layout guidance](docs/ui/LAMI_STANDARD_LAYOUT.md)
- [Android CI](.github/workflows/ci.yml)

## Community

Issues, discussions, feature requests, and device reports are welcome.

Useful report topics include:

- Android device and OS version
- Ollama backend behavior
- LiteRT / MediaPipe local inference behavior
- TTS / ASR expectations
- QNN / NPU diagnostic results
- Sprite character and personality sharing ideas
- Device compatibility reports
- Edge AI experiment notes
- Bug reports and performance diagnostics
- Sprite and UX ideas

## Project Maturity

LAMI is currently an actively evolving experimental project. Architecture, local inference workflows, diagnostics, and character systems may change over time as Android Edge AI tooling and device behavior become clearer.

## Attribution

LAMI is its own Android project, but parts of the repository history and notices acknowledge prior Ollama Android client work. See `NOTICE` for the current attribution details. This README intentionally describes the current LAMI direction rather than presenting the app as an Ollama-only client.

## License

This project includes a `LICENSE` file containing the Apache License, Version 2.0.

See `NOTICE` for third-party attribution, including MIT-licensed upstream material referenced there.

<!--
Suggested GitHub Topics:
edge-ai, local-ai, local-llm, litert, mediapipe, android-ai,
on-device-ai, ai-assistant, sprite-animation, local-inference,
offline-ai, character-ai
-->
