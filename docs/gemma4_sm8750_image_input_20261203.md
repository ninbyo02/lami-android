# Gemma 4 E2B SM8750 local image input

## Supported route

- Model: `ninbyo02-gemma-4-E2B-it-SM8750-NPU.litertlm` or
  `gemma-4-E2B-it_qualcomm_sm8750.litertlm` (including the existing numeric import prefix).
- Confirmed desktop bundle: 3,016,294,400 bytes,
  SHA-256 `41dd675fbe735b6029012b5576a5716bac614fd8156de0128db4c9dff3cebd4e`.
- Language generation: `Backend.NPU(nativeLibraryDir)`.
- Vision encoder: `Backend.CPU()`; vision adapter: CPU, as configured by LiteRT-LM.
- Image preprocessing: Android `ImageDecoder`, EXIF orientation applied, maximum
  1280 pixels on the long edge, JPEG quality 85, up to 10 attachments per message.
- Runtime dependency remains LiteRT-LM Android 0.11.0 on the standard variant.

This is a hybrid CPU/NPU route. It does not claim that all image processing runs
on the NPU. Structural parsing confirmed vision encoder, adapter, and end-of-vision
sections in this bundle. The vision encoder's operator-code table contains only
builtin TFLite operators, with no QNN dispatch custom op; the `QNN` string alone
was not evidence that the vision encoder was precompiled for NPU execution.

## App behavior

The existing composer image picker and attachment previews are reused. Local image
requests require the supported SM8750 model and an enabled normal NPU route.
Image-only requests use the same default question as the server route:
`この画像について説明して。`

Images are saved under app-private `files/chat_attachments`, with their file URIs
stored in the existing message attachment columns. Current and restored user turns
carry `Content.ImageFile` through `Contents` in both blocking and streaming
Conversation API calls. When a resident text-only engine first receives images,
it is recreated with vision enabled and bounded completed history is restored.
Existing chat/model/lifecycle reset behavior remains in use.

An image or image-history failure is finalized as a failed response. It does not
enter the existing text-only GPU/CPU retry or canned-greeting path. Missing images
and oversized attachment lists fail rather than silently dropping image content.
Image count and separate language/vision backends are recorded in diagnostics.

## Validation

App Kotlin compilation and 123 related standard-debug unit tests passed in an
isolated copy, covering Content construction, image-only input, history restoration,
model and route gating, missing attachments, and failure/cancellation policy.
Android test sources also compiled successfully. The device tests were not run.
`ChatAttachmentImagePreparerInstrumentedTest` covers JPEG normalization, durable
storage, and removal of partially prepared files on failure.

No live image inference was measured: `adb devices -l` returned no devices.
The Android image-decoding tests also require a connected device.

## Device check

1. Use a standard build containing the existing enabled NPU runtime and this change.
2. Select the supported SM8750 bundle and NPU for local inference.
3. Attach a small, recognizable photo and ask for a brief description. Repeat once
   with no text, then ask a follow-up and reopen the chat to check restored history.
4. Confirm the answer depends on the image. Inspect the existing
   `npu_kotlin_conversation_generation_telemetry.txt` and logcat for
   `image_input_count`, `vision_backend=CPU`, and `language_backend=NPU`.
5. Run `ChatAttachmentImagePreparerInstrumentedTest` for the image preparation checks.

Device validation is still required for the packaged native runtime's actual
multimodal execution, quality, memory use, and cancellation behavior.
