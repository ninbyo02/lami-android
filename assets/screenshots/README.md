# README screenshots

The English and Japanese READMEs share three full-screen PNG captures from a Pixel 7 AVD running Android 15 (API 35, x86_64) at 1080 × 2400. They were captured on 2026-12-17 from Standard Debug built from the development worktree based on `e4af9035b`.

| Capture | Emulator state |
| --- | --- |
| [Chat](emulator-chat.png) | Two Japanese chat turns with the built-in LAMI sprite and Markdown output. |
| [Model selection](emulator-inference-target.png) | Lami Control showing server and on-device inference choices and the available test model. |
| [Sprite editor](emulator-sprite-editor.png) | The built-in sprite sheet in **Settings → デバッグツール → Sprite Editor**. |

The chat uses scripted replies from a local OpenAI-compatible test server. For device and accelerator checks, see the [verification record](../../README.md#verification-status).

## Refresh the screenshots

Install the current Standard Debug APK on an emulator, open the relevant screen, and save the PNG. Substitute the emulator serial shown by `adb devices -l`.

```bash
android screen capture --device=emulator-5554 -o assets/screenshots/emulator-chat.png
```

Use sample data for any conversations or connected accounts that appear on screen. Check the captured PNG at full size and confirm its link and caption in both READMEs.
