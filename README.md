# LAMI Android

[日本語版 README](README_ja.md)

Android-first local AI assistant platform focused on Edge AI, LiteRT, on-device inference, Qualcomm NPU acceleration, expressive sprite characters, and future shareable AI personalities.

## Overview

LAMI (ラミィ) is an Android app project for building a local-first AI assistant experience on mobile devices. The project focuses on Android-native chat, on-device inference, Qualcomm NPU acceleration, expressive character UI, voice interaction, developer diagnostics, and future shareable AI personality formats.

LAMI can integrate with Ollama, but it is not intended to be an Ollama-only client. Ollama is one supported backend path alongside Android local inference work based on LiteRT / MediaPipe-style local LLM APIs and the Qualcomm NPU development-preview route.

Package name:

```text
io.github.ninbyo02.lami
```

## Project Scope

LAMI is not only an Ollama UI. The project is an Android-native local AI platform direction for experimenting with Edge AI workflows, local inference runtimes, character-oriented interaction, and mobile-first diagnostics.

## Features

### Implemented / Available

- Android chat UI built with Jetpack Compose
- Ollama backend integration
- Streaming response UI
- Android text-to-speech support
- **NPU development preview** for isolated Qualcomm NPU validation on SM8750
- Standard-route contracts for UI append, TTS, DB persistence, Markdown rendering, and pseudo streaming; combined Release validation is pending
- Local inference integration hooks and probes
- Inference statistics and developer diagnostics
- Sprite animation state handling and debug settings

### Experimental

- LiteRT / MediaPipe local LLM flow
- Held local engine lifecycle optimization
- Tokenizer-based local inference statistics
- Sentence-based streaming TTS
- Sprite animation/debug configuration tooling
- GPU Experimental backend
- Native token streaming research

### Planned

- LAMI ASR integration
- User-facing sprite character editor
- QR-based sprite/personality sharing
- Shareable local AI personality format
- Contribution guide and public project documentation cleanup

## Current Focus

- LiteRT local inference experiments
- Android Edge AI workflows
- Sprite state system and character feedback
- Streaming UX for chat, local inference, and TTS
- Local inference diagnostics and runtime visibility
- NPU development-route evidence and compatibility cleanup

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

### Current

- Ollama backend support
- Android local inference experiments
- LiteRT / MediaPipe exploration
- Streaming response UI
- Inference diagnostics and developer stats
- NPU inference validated on SM8750 through the isolated `customBuildExperimentDebug` route
- Markdown, TTS, DB persistence, and pseudo-streaming contracts implemented; combined Standard Release validation is pending

### Future / Experimental

- Native token streaming research
- Local ASR integration
- Shareable AI personalities

NPU is a development-preview route for explicit selection, not the Automatic default. Hardware inference is validated on SM8750 in an isolated debug flavor; Standard Release wiring, device compatibility expansion, and native token streaming remain pending.

## Research Status

| Area | Status |
|---|---|
| Ollama backend | Available |
| LiteRT integration | Experimental |
| Local inference diagnostics | Active development |
| Streaming TTS | Experimental |
| Qualcomm NPU route | DEV validated / Standard promotion pending |
| GPU backend | Experimental |
| ASR integration | Planned |
| Sprite personality sharing | Planned |

## Non-Goals / Current Limitations

- Local inference, including the NPU development-preview route, remains experimental and may vary by model, runtime, and device.
- Device compatibility may vary, especially for Edge AI and accelerator-related experiments.
- The NPU development preview is explicit user selection and is not part of Automatic backend selection yet.
- NPU pseudo streaming uses finalized safe text; native token streaming is not implemented.
- GPU remains experimental and should not be treated as production-ready.
- Full offline workflows are still evolving.
- The README describes project direction and current integration work, not a finished stable release.

## User-Facing Backends

| Backend | Status | Notes |
|---|---|---|
| Automatic | Recommended default | Keeps the app on the safest default route. NPU is not automatically selected yet. |
| CPU | Stable candidate | Local fallback / usable route candidate. |
| GPU Experimental | Experimental | GPU route remains blocked from promotion due to output quality issues. |
| NPU Preview | Development validated | SM8750 hardware inference is validated in an isolated debug flavor. Standard Release integration with UI, TTS, DB, Markdown, and pseudo streaming is pending. |

## Architecture Overview

```text
Android UI (Jetpack Compose, sprite character UI, TTS)
  |
  v
Backend abstraction and runtime selection
  |
  +-- Ollama backend (available)
  |
  +-- LiteRT / MediaPipe local inference path (experimental)
  |
  +-- CPU local route (stable candidate)
  |
  +-- GPU backend (experimental)
  |
  +-- NPU development route (Qualcomm NPU, explicit selection)
        |
        +-- SM8750 isolated hardware validation: complete
        +-- UI / TTS / DB / Markdown contracts: implemented
        +-- Standard Release combined promotion: pending
```

The current architecture keeps backend work separated from the Android UI so that Ollama integration, local inference experiments, diagnostics, and future accelerator paths can evolve without making the app an Ollama-only client.

## Architecture / Backends

### Ollama Backend

The Ollama backend is an available integration path for users who already run an Ollama-compatible model service. LAMI keeps this as one backend option rather than the whole product identity.

### Local LiteRT / MediaPipe Backend

Local inference support is experimental. The repository contains LiteRT-LM / MediaPipe-style probing, engine lifecycle work, streaming attempts, and local inference statistics plumbing. Model compatibility, runtime behavior, and performance should be treated as active development areas.

### Qualcomm NPU Development Path

The Qualcomm NPU route has two separately verified parts: SM8750 hardware generation in the isolated `customBuildExperimentDebug` flavor, and standard-route contracts for UI append, TTS, DB persistence, Markdown, and pseudo streaming. These parts have not yet passed a combined Standard Release device validation, so the route remains a development preview and is not part of Automatic backend selection.

The development route keeps a kill switch and compatibility diagnostics. Legacy internal values such as `selected_backend=NPU_S5` and `route_family=npu_s5` may still appear in copied diagnostics for parser compatibility.

See `docs/release_notes_npu_beta_milestone.md` for the historical staged NPU milestone notes.

### ASR, TTS, and Personalities

TTS support is available. ASR integration, richer sprite editing, QR sharing, and a shareable local AI personality format are planned project directions.

## Platform Requirements

- Android 14 or later (`minSdk 34`)
- Compiled and targeted against Android 16 (`compileSdk 36`, `targetSdk 36`)
- Public server endpoints must use HTTPS. Plain HTTP is accepted only for explicitly configured loopback, private LAN, link-local, or Tailscale-range endpoints.
- CPU, GPU, and NPU availability still depends on the device, model, and runtime combination.

## Supported / Tested Devices

| Device | Status | Notes |
|---|---|---|
| Nubia Z70S Ultra | NPU development-preview validation device | SM8750 isolated Qualcomm NPU route validation |
| Android Emulator | Supported | Development and testing |

Device reports are welcome, especially for Android local inference, LiteRT / MediaPipe behavior, and accelerator diagnostics.

## Screenshots

These screenshots are captured from the current LAMI Android app. They are intended to show the real Android UI and active development direction, not polished marketing mockups.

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

- Local ASR integration (planned)
- NPU Standard Release promotion and device compatibility expansion
- Native token streaming research
- Shareable sprite personalities (planned)
- QR-based sharing format (planned)
- Multi-backend local inference (experimental direction)
- More expressive sprite states (planned)
- Local memory systems (planned / research)

## Roadmap

- [ ] Replace legacy screenshots with current LAMI Android screenshots
- [x] Complete the isolated SM8750 NPU development milestone
- [ ] Promote NPU to Standard Release with combined integration validation
- [ ] Expand NPU device validation
- [ ] Evaluate NPU for future Automatic backend enrollment
- [ ] Research native token streaming for NPU
- [ ] Stabilize remaining LiteRT local inference paths
- [ ] Improve local inference statistics
- [ ] Add LAMI ASR integration
- [ ] Add user-facing sprite editor
- [ ] Add QR sprite/personality sharing format
- [ ] Define shareable local AI personality format
- [ ] Prepare contribution guide
- [ ] Clarify release process and public documentation

## Development

Open the project with Android Studio or use the Gradle wrapper from the repository root.
Building the GenieX native libraries requires Android NDK 28.2.13676358, CMake 3.22 or later, Ninja, Python 3.9 or later, Git, and tar. The first build downloads the pinned sources.

Current Android configuration:

- Application ID: `io.github.ninbyo02.lami`
- Minimum SDK: 34
- Target SDK: 35
- Compile SDK: 35
- Java compatibility: 11

Build a debug APK:

```bash
./gradlew :app:assembleDebug
```

Run unit tests:

```bash
./gradlew test
```

The repository also includes `update.sh`, a single-developer helper script for local update, build, install, test, and publish workflows. It is optional and should be reviewed before use:

```bash
./update.sh
./update.sh publish -m "docs: update README"
```

For local update behavior, see `docs/update_sh_local_workflow.md`. By default,
`./update.sh update` stops on a dirty worktree instead of creating an automatic
WIP commit.

## Documentation

- [ADK Kotlin adoption assessment and implementation plan (Japanese)](docs/adk_kotlin_adoption_plan_ja.md): current implementation coverage, Spark / Tool / Memory contracts, compatibility gates, and staged implementation backlog.
- `docs/update_sh_local_workflow.md`: local `update.sh` dirty-worktree policy.
- `docs/ui/LAMI_STANDARD_LAYOUT.md`: LAMI UI density, spacing, and inset guidance.
- `docs/qualcomm-qnn-npu-setup.md`: current QNN / NPU setup notes and limitations.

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
