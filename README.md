# LAMI Android

[日本語版 README](README_ja.md)

LAMI (ラミィ) is an Android AI assistant that can run a model on your phone or connect to your own inference server. Its animated character shows when LAMI is listening, thinking, or speaking. You can type, attach files, or talk to LAMI in live conversation mode on supported devices.

**Development preview · Android 14 or later**

[Quick start](#quick-start) · [Features](#features) · [Development](#development)

## Screenshots

| [Chat with LAMI](assets/screenshots/emulator-chat.png) | [Model selection](assets/screenshots/emulator-inference-target.png) | [Sprite editor](assets/screenshots/emulator-sprite-editor.png) |
| :---: | :---: | :---: |
| <img src="assets/screenshots/emulator-chat.png" alt="LAMI's character next to a conversation about getting ready to leave" width="236"> | <img src="assets/screenshots/emulator-inference-target.png" alt="Lami Control with server and on-device inference choices and an available model" width="236"> | <img src="assets/screenshots/emulator-sprite-editor.png" alt="Sprite editor showing nine LAMI expressions on a transparent grid" width="236"> |

Captured on an Android 15 emulator with Standard Debug. The chat uses sample replies from a test server. [Capture notes](assets/screenshots/README.md)

## Quick start

### Build and install

Start with an Android 14+ device or emulator, JDK 21, and the [Android build tools listed under Development](#development). Run these commands with one Android device connected to `adb`.

```bash
git clone https://github.com/ninbyo02/lami-android.git
cd lami-android
./gradlew -Plami.allowMissingQairt244Jni=true :app:assembleStandardDebug
adb install -r app/build/outputs/apk/standard/debug/app-standard-debug.apk
```

### Send your first message

#### Connect to your inference server

1. Start the service and make a model available. Scroll down in **Settings** to **サーバー設定 → PCを追加**. Enter the PC’s LAN address, or `10.0.2.2` from an emulator running on that PC.
2. Pick a service preset or register the PC and use **サービスを追加 → OpenAI互換**. Open the service details and enter its port, API path, and key as needed. Tap **接続を確認**, save, and select the endpoint.
3. In chat, tap the model name to open **Lami コントロール**. Choose **サーバー**, select a model, and send a short message.

#### Run a model on Android

In **Settings → ローカルモデル**, import a compatible LiteRT-LM or GenieX GGUF model. In chat, open **Lami コントロール**, choose **ローカル**, and send a short message. Runtime availability depends on the build, model, and device. [Model downloads and setup (Japanese)](docs/model-setup.md)

## Features

**[Complete user-facing feature catalog (Japanese)](docs/user_feature_catalog_ja.md)** — detailed actions, setup requirements, and the distinction between implemented, experimental, and in-development features.

The feature list covers the development source. Experimental features have additional runtime or device requirements. See the [verification record](#verification-status) for the configurations tested on `main`.

### Implemented / Available

| Area | Implemented scope |
|---|---|
| Chat and history | Jetpack Compose chat, streaming display, Markdown/code blocks, attachments, Room-backed conversation storage, and chat-title search. |
| Live conversation | Voice conversation with a character view, optional camera, and an interaction lock. Requires a configured chat model and a supported speech recognizer. |
| Screen questions | Ask about the screen shown when invoking LAMI as the Android assistant. Requires an image-capable model and permission to use screenshots. |
| Remote models | Register inference servers and choose a model in chat. Media and tool support depend on the selected server/model and capability checks. [Server types](#remote-backends) |
| Local-model controls | Model import/selection, backend routing, lifecycle management, inference statistics, and diagnostics. The inference runtimes below remain experimental. |
| Agent tools and skills | Bounded tool execution, web search, device time/weather tools, and scoped home-appliance control. Bundled `web-search`, `google-calendar`, `device-motion`, and `link-test-payment` skills are loaded by the app. |
| Daily assistance | Device time, weather, current location, timers, one-shot reminders, and supported sensors. |
| Spaces | Create, save, revise, restore and place personal HTML/TypeScript pages; optional read-only service panels. |
| Task Center (limited MVP) | Persistent tasks, steps and approvals for runtime checks, approval demo and the current-week calendar query. |
| Drive Lite | Arithmetic checks, unit conversions, threshold comparisons and balanced three-phase Y circuit calculations. |
| Drink menu | On-device OCR of photographed menus, candidate review and drink pairing suggestions. |
| Calendar | Confirmed creation of timed single events from Japanese text or on-device Japanese OCR, and queries against calendars synchronized to the device. |
| Link test payments | Create a JPY test spend request through the authenticated PC bridge and Link CLI, approve it in Link, and verify the test virtual card. [Setup and usage](tools/codex_bridge/README.md#linkテスト決済). |
| Device level | Accelerometer-based tilt/stability readings, continuous level measurement, spoken guidance, and silence while holding the center. |
| HTML | Download completed HTML to Downloads/LAMI and run it in an installed browser, including a local browser-player route for sensor APIs. |
| Codex on a PC | Optional authenticated bridge to an installed Codex CLI, using the selected compatible service and model. [PC setup and supported services](tools/codex_bridge/README.md) |
| Voice input and output | Android on-device Japanese speech recognition when the device provides it, Android TTS, voice selection, and reply playback controls. |
| Sprites | State-based animation, persistent animation settings, and a PNG sprite editor under Settings → Debug tools. |
| Model checks | Persistent results for image, video-frame, video-audio-track, and tool-calling checks; the latest 50 entries per feature are retained. |

### Experimental

- Generic HTTPS MCP and Google Workspace MCP: explicit tool/argument review and one-time approval. Workspace needs dedicated OAuth configuration and real-account validation. [Setup](docs/mcp_workspace_mvp_ja.md) (Japanese).
- SESAME / WiFi Module 2 integration (added 2026-12-14): native setup, cloud status/battery, explicit lock, and device-authenticated unlock. Open **Settings → セサミの鍵** or type **セサミ** in chat. Real-lock and device-authentication validation is pending. [Setup and behavior](docs/sesame-wifi2-integration.md).
- LiteRT-LM local CPU/GPU inference, model-dependent image/audio/video input, held-engine reuse, and performance tuning.
- Qualcomm NPU inference, including a gated Conversation API route with asynchronous partial responses. Automatic routing can consider an eligible configured NPU model; a compatible build, native runtime, model, and device are still required.
- GenieX GGUF inference and streaming, with backend/model/device-specific requirements.
- Neural voices such as Qwen and Supertonic, streaming speech, pronunciation/prosody tuning, and accelerator-specific voice runtimes. Model assets and the matching runtime must be available.
- Independent ReazonSpeech/Sherpa ASR infrastructure. The current chat microphone path uses Android on-device recognition; this infrastructure is not the default chat recognizer.
- Broader model/tool interoperability and device compatibility. A successful capability probe is evidence for the tested configuration, not a guarantee for every request.

### Planned

- Extend the limited persistent task/step/approval MVP to general-purpose execution, and implement a general long-term memory manager. Conversation history, specific caches and the limited task MVP already exist.
- ADK Kotlin runtime integration.
- Import and execution of arbitrary third-party skill packages.
- QR-based sprite/personality sharing and a package combining character images, animations, settings, and skills.
- Further contribution and release documentation.

<details>
<summary>Feature walkthroughs</summary>

### Google Calendar registration and queries

Attach an appointment image and send a Japanese request such as “この予約をGoogleカレンダーに登録して”, or use **＋ → カレンダーに登録**. Bundled on-device Japanese OCR extracts appointment details without requiring vision support from the selected chat model. Text-only requests also work. Review and correct the draft, grant calendar read/write permission, choose a writable synchronized Google calendar, and press **登録**.

For medical-facility names, the dialog shows a crop of the source image for confirmation. Conflicting OCR candidates are not silently accepted. Editing the facility name updates automatically derived title/location fields. Missing or ambiguous dates must be resolved before saving.

A request such as “8時45分から9時30分まで移動時間を入れてください。19日。” creates a 45-minute travel draft without requiring a location. A bare day such as “19日” resolves to the next occurrence on or after the device's current date, and the completed date is shown for review.

Saving uses Android's Calendar Provider, verifies the saved event by reading it back, and avoids duplicates with the same calendar, title, interval, and location. The app requests synchronization; this does not confirm completion of Google cloud synchronization. Creation currently supports timed single events. Existing-event editing/deletion and creation of recurring/all-day events are not provided by this flow.

Ask “今日の予定は？” or “来週の予定一覧” to read actual synchronized events directly into chat without model-generated calendar answers. Read-only Google calendars, all-day events, and recurring instances are included. Queries require read permission; at most 100 results are returned with a truncation notice. If Google Calendar was force-stopped, open it manually to restore its operation.

When TTS is enabled, calendar results and verified save receipts use the selected voice. Display-only sync/time-zone details are omitted from speech, and reopening the screen does not automatically replay old results. Supertonic's Japanese reading corrections affect speech without changing the displayed text.

### HTML download and browser execution

Completed HTML code blocks offer **ダウンロード** (Download), which saves a UTF-8 `.html` file under **Downloads → LAMI**, preserving inline CSS and JavaScript. In-progress code does not offer these actions. After saving, **保存ファイルを開く** opens the file through Android's app chooser.

**ブラウザで実行** runs the current HTML in a fresh loopback-only browser session with a random `.localhost` host, a new port, and an opaque sandboxed origin. Inline CSS and JavaScript and embedded media can run offline. The Content Security Policy blocks external resources, script connections, forms, frames and workers, and the sandbox restricts access to browser storage. Chrome 152 and later also enforce the connection allowlist for navigation, DNS prefetch and WebRTC, allowing only the session's own page URL. Older browsers enforce the policies supported by their engine. Use a browser with connection allowlist support for untrusted generated HTML. [Connection Allowlists](https://developer.chrome.com/blog/connection-allowlist-announcement)

Motion sensors are disabled when a new execution is requested. Enable **モーションセンサーを許可** in the launch dialog if the HTML needs them. **センサー診断** opens the bundled sensor diagnostics. Browser permissions, browser API support and device sensors determine which sensor features work. Close the browser tab to stop its JavaScript. The notification's stop action or session timeout closes the local servers, so reopen an expired page from LAMI to reload it. Saved and shared HTML files contain the original source and use the policies of whichever external app opens them.

### Device level and spoken guidance

Use a Japanese request such as “水平器を開始して” for continuous accelerometer-based measurement. The panel shows tilt and stability, supports 3/5/10-second guidance intervals and 0.5/1/2-degree tolerances, and suppresses repeated speech while the center is held. Stop measurement from the panel. Angles are indicative measurements from the phone's sensor.

### Agent tools and Codex

The app implements specific tool workflows and a bounded appliance-control agent. Tool availability depends on configured services, permissions, model capability, and the workflow's confirmation rules. Bundled skill documents do not provide an arbitrary script or skill-package runtime.

With **CodexでPC作業** enabled, the PC bridge passes the selected supported service and model to a dedicated Codex app-server process. Turning it off returns requests to the normal inference connection. PC-side file editing and command execution require an installed Codex CLI, the bridge endpoint and key, and a service that supports the Responses API and tool calling. [PC setup and constraints](tools/codex_bridge/README.md)

### Sprite editing and animation settings

Open **Sprite Editor** and **Sprite Settings** from **Settings → デバッグツール** (Debug tools). The editor supports PNG import, selection editing, copy/paste, undo/redo, palette and color adjustments, background removal, resizing, mouth-region configuration and preview, local saving, PNG export, and applying an edited image to the current sprite. Local Save and PNG Export are separate operations.

Sprite Settings provides per-state frame sequences, timing, insertion animations, normal and face crop regions, mouth-region composition and mouth pose selection, previews, persistent settings, and JSON copying. Preview chat, live conversation, and About at their actual display sizes in light and dark themes. QR sharing and a complete personality-sharing package remain planned.

For custom characters, use a transparent 288×288 px PNG with nine 96×96 px cells in a 3×3 grid and centered 88×88 px normal crops. The [sprite image specification and authoring guide (Japanese)](docs/ui/SPRITE_IMAGE_SPEC_JA.md) includes downloadable PNG/SVG guides, recommended expression placement, mouth-region sizing, and face crop adjustment instructions.

</details>

## Model downloads and setup

The setup guide covers pinned Nemotron GGUF/mmproj downloads and Japanese ASR. LAMI Supertonic 3 Light5 and Laya SM8750 are being prepared for distribution under `ninbyo02`, the same name used on GitHub. [Model setup (Japanese)](docs/model-setup.md) · [Hugging Face profile](https://huggingface.co/ninbyo02) · [Release materials](distribution/huggingface/README.md)

Import the Light5 base bundle and optional GPU/NPU data from **Settings → 音声・補助モデルの取り込み** using a folder or ZIP. Preview the imported voice before applying it to chat. The setup guide lists the device and runtime requirements. Laya model import is available only in Debug builds.

## PC tasks with Codex

LAMI can use Codex CLI on a Linux PC to edit files and run commands with a local model. The PC setup detects running inference servers such as Lemonade, Ollama, Strata, and YASAKANI. Scan its QR code in LAMI, then select and verify the backends you want to register together. [LAMI Codex setup guide (Japanese)](tools/codex_bridge/README.md#はじめてのセットアップ)

### SSH on the same LAN

HTTPS is the default. For an SSH connection at home, start the PC gateway with `serve --pair` and scan the displayed QR in **設定 → サーバー設定 → QRでPCを追加** (Settings → Server settings → Add PC by QR). Choose the services to register together. The same SSH connection carries traffic for the Codex bridge and the registered inference services. [PC setup and Android reconnection checks](tools/codex_bridge/README.md#同じ-lan-の-pc-を-ssh-で登録する)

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
- Chat history, title search, specific caches and a limited persistent task MVP are available. General long-term memory and unattended autonomous task execution remain incomplete.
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
| Remote server | Implemented connections | Requires a configured server. Media/tool support depends on the model and provider. [Server types](#remote-backends) |

## Architecture Overview

| Layer | Current implementation |
|---|---|
| Android UI | Compose chat, sprite editor/settings, voice controls, calendar/level/HTML workflows |
| Persistence | Room chat/message history, preferences, and per-feature diagnostic history |
| Inference | Remote providers, LiteRT-LM CPU/GPU routes, gated NPU Conversation route, GenieX |
| Tools | Bundled skills, scoped tool execution, appliance-control loop, optional PC Codex bridge |

Together with these components, a limited persistent task/step/approval MVP, Spaces and an experimental MCP route exist. General task execution, a long-term memory manager and ADK integration remain separate planned work.

## Architecture / Backends

### Remote backends

The server settings include presets for Ollama, Lemonade, Strata, YASAKANI, LM Studio, vLLM, and LAMI Gateway on Termux, plus a custom OpenAI-compatible endpoint. Model, media, and tool capabilities are provider-dependent. The optional Codex PC bridge reuses the selected supported service and needs its own authenticated PC connection.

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

## Roadmap

- [ ] Review screenshots against the intended release build
- [x] Complete the isolated SM8750 NPU development milestone
- [x] Implement the gated NPU Conversation streaming route and conditional Automatic selection
- [ ] Complete NPU distribution promotion and combined product/lifecycle validation
- [ ] Expand NPU/GPU device validation
- [ ] Stabilize local inference and media/tool compatibility
- [x] Integrate Android on-device Japanese voice input
- [ ] Improve neural speech quality and latency
- [ ] Complete and validate the independent local-ASR runtime integration
- [x] Provide PNG sprite editing/export and per-state animation settings under Debug tools
- [ ] Extend sprite editing and character expressions
- [x] Provide calendar registration/queries, level measurement, and HTML saving/browser execution
- [x] Integrate the optional PC Codex bridge for selected remote services/models
- [x] Implement a limited persistent task/step/approval MVP
- [ ] Extend general-purpose task execution and complete a long-term memory manager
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

Run `./scripts/emulator.sh chat-smoke` to send a prompt with a scripted response, stop generation, resend the prompt, and reopen its history after an app restart on an emulator. [AVD selection and setup](docs/emulator_development_workflow_ja.md#現行のstandarddebugで会話を検証する)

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

- [Complete user-facing feature catalog (Japanese)](docs/user_feature_catalog_ja.md): detailed actions, requirements, and availability boundaries.
- [Persistent tasks and Task Center (Japanese)](docs/persistent_task_mvp_ja.md).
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
