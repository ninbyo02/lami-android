# SESAME / WiFi Module 2 integration

## Scope

LAMI connects to the official CANDY HOUSE SESAME OS3 Web API from the Android app.
The integration supports one registered lock, status updates, conversational lock,
and unlock after Android device authentication. Explicit requests use an on-device
parser without a language model. Unfamiliar relevant phrasing can use the selected
local or server chat model for a bounded clarification, not direct physical execution.
No separate home server is required.

This implementation was prepared against `main` at
`7d55ce0d44f0d94f9b4fc389b84ae1313c23dc83` on 2026-12-14.
The user's bridge was identified as WiFi Module 2. The initial integration was
installed and the user reported successful operation. The conversational extension
below was prepared on 2026-12-15; its automated checks do not operate the real lock.

## Setup and use

1. Pair the lock and WiFi Module 2 in the official SESAME app and confirm the official
   app can reach the intended lock remotely.
2. In LAMI, open **Settings → セサミの鍵**.
3. Enter a display name, the **lock body's UUID**, and the CANDY HOUSE API key.
   The WiFi Module 2 identifier is not the lock UUID.
4. Optionally enter the lock's 32-hex-digit secret key. Without a secret key, this
   registration is read-only.
5. Save, then use **状態を更新** to fetch the cloud state.
6. **施錠** opens a confirmation naming the target lock. **本人確認して解錠**
   opens the same explicit confirmation and then Android strong biometric or
   device PIN/password/pattern authentication.

The setting screen links to the [official Web API guide](https://candy-house.github.io/API_document/ja/SesameOS3/webapi).
Enter credentials only in the native setting fields. They are not needed in chat.

For the same UUID, leaving either credential field empty preserves its stored value.
Changing the UUID requires entering an API key again and does not reuse the previous
device's secret. To downgrade an existing registration to read-only, remove that
registration and register it again without a secret key.

**登録を解除** removes LAMI's local configuration; it does not delete the lock from
the official account or send any lock command. If the stored configuration cannot be
read, the editor offers **保存した設定を解除してやり直す** with a separate confirmation.

## Conversation entry points

Normal text, ordinary microphone transcription, and the final raw transcript from
live conversation use the same request handler. For example, with a registration
named 玄関:

| Request | Behavior |
| --- | --- |
| セサミの設定 | Open the full settings panel; the user closes it when finished |
| ラミィ、玄関の鍵を開けてもらっていい？ | Authenticate with Android and unlock |
| 玄関の鍵、閉めておいて | Confirm and lock |
| もう鍵をかけちゃって | Use the one registered lock, confirm and lock |
| さっきの鍵、ちゃんとかかった？ | Fetch and report the lock state |
| 出かけるから玄関お願い | Ask which operation the user intends |

Conversation operations use a compact temporary native dialog. On success,
already-satisfied state, cancellation, failure, or unknown readback, the dialog closes
and the result remains in the originating thread as an ordinary reply, including
unknown and failed results with their original warnings and observation timestamps.
**セサミの操作を表示** explicitly expands the result controls; **閉じる** collapses
them without deleting the reply. Starting another request, moving to a new turn,
or reopening the thread leaves them collapsed. **状態を再確認** issues only a fresh
status GET; both it and **設定を確認** collapse the controls before proceeding. Unknown results
never trigger automatic command resubmission. Observation timestamps distinguish an
observed state from a current guarantee. The settings editor remains open for editing.

By default, an explicit conversational lock request still opens a short confirmation.
**Settings → セサミの鍵 → 会話からの施錠の確認を省略** enables direct locking for clear
requests to that registration. This option is bound to the device and configuration
revision, is disabled for read-only registrations, and does not affect unlocking.
Sending an unlock command always requires Android strong biometric or device credential authentication;
conversation unlock does not add a redundant app confirmation before that OS prompt.
A fresh affirmative reply to a question that already names one target and one lock
action counts as the conversational confirmation, while action choices and corrections
still require explicit confirmation.

Ambiguous requests receive an app-written question. Its context is tied to the chat,
live session, target, configuration revision, and a 60-second monotonic deadline.
It is consumed once and cleared on cancellation, topic change, backgrounding, or
owner change. If local grammar cannot resolve relevant phrasing, the selected chat
model receives only the current user text and public display name. Classification
has a 15-second limit. Model candidates must pass a strict schema, literal-evidence,
and target check; a model-proposed lock or unlock always asks a new question first.
Credentials and prior chat history are excluded from this classification prompt.

Live conversation pauses microphone capture while confirming, authenticating,
operating, and speaking the result, then returns to the same conversation. Existing
wake-name, speaker/follow-up, and echo policies remain active during clarification.
When wake-name detection is required, a short answer must include the wake name or
pass the existing verified follow-up path. A pending question alone never bypasses
these checks. Session, turn, request, and operation IDs prevent old
or duplicated ASR and results from being executed or delivered twice. Navigation does
not redirect a completed result or its speech into another chat.

Quoted, negative, advisory, future, conditional, and compound requests do not enter
the physical action path. Text containing attachments and web-search mode keep their
existing routes. Live speech must have a final raw ASR transcript: WAV-only model
input, history-corrected text, model answers, and camera descriptions cannot issue a
lock command. The original native settings panel remains available for manual use.

## State and completion semantics

The panel displays lock position, battery percentage/voltage when available, optional
WiFi connection status, the timestamp supplied by the cloud, and LAMI's receive time.

- Lock state is separate from whether the door is open or closed. No door sensor is
  inferred from the lock position.
- A fresh HTTP response does not make an old cloud observation current. A nearby
  HTTPS `Date` header can corroborate the cloud observation when the handset clock
  differs by up to five seconds. Without it, the handset clock is the reference.
- An observation is fresh for at most 60 seconds. The display clock changes freshness
  without polling the network. Reopening the panel clears the cached observation, so an
  earlier unknown result cannot turn into an apparently confirmed state on reopen.
- Missing `wm2State` is unknown, not evidence of a connected bridge. An explicit
  `false` blocks commands.
- A successful pre-command GET is required. An old cloud observation by itself does
  not prevent an explicitly confirmed command. A fresh observation already matching
  the requested position can avoid an unnecessary POST.
- HTTP 2xx for a command means request acknowledgement. LAMI checks status separately,
  up to three GET attempts within six seconds.
- Completion requires the requested position, a new current observation at or after
  the command's second on the applicable clock, and a receive time after dispatch.
  The result describes the observed position.
- Timeout, transport failure, cancellation after dispatch, or unconfirmed readback
  remains an unknown result. LAMI never automatically resends the command.

## Operation and credential boundaries

`SesameController` binds each confirmation to a random one-use ID, the exact action,
the full current configuration, a registration revision, and a 60-second monotonic
deadline. Concurrent operations are rejected instead of queued. Authentication
failure, cancellation, changed credentials, expiry, and screen disposal revoke the
confirmation. There is no persisted command queue or process-restart replay.

Backgrounding while confirming or operating cancels the panel, except for the OS
authentication flow, which must return to a resumed Activity before it can continue.
An idle setup form is retained in memory while the user visits the official app to
copy registration values. No command is resumed on returning to that form.

Configuration is encrypted with AES-256-GCM using an Android Keystore key and written
atomically under `noBackupFilesDir`. Secret fields are masked, not prefilled or saved
with Compose state restoration, and the dialog uses `SecureOn`. Network errors and
controller messages discard response bodies and exception causes. Credentials are
not included in public controller state, model prompts, or chat messages.

## API details

Only the fixed HTTPS host `app.candyhouse.co` is used.

- GET `/api/sesame2/{lockUUID}` with `x-api-key`.
- POST `/api/sesame2/{lockUUID}/cmd` with command 82 (lock) or 83 (unlock).
- No toggle, restart, device-management, bulk, or unattended automation endpoint.
- AES-CMAC signs bytes 1–3 of the 4-byte little-endian Unix-seconds value. The official
  example time `1621854456` becomes signing input `88ab60`. The REST request uses
  the full 16-byte MAC, expressed as 32 hex digits.
- The fixed history marker is `LAMI` (Base64 `TEFNSQ==`).
- Network retries and redirects are disabled. The POST request body is also marked
  one-shot to prevent OkHttp follow-ups from replaying it.
- Status JSON is bounded to 64 KiB and parsed with type checks. Timestamp examples in
  the official guide use seconds despite a millisecond label; this client accepts
  integral seconds or milliseconds without replacing them with the receive time.

References:
[official Web API](https://candy-house.github.io/API_document/ja/SesameOS3/webapi),
[RFC 4493](https://www.rfc-editor.org/rfc/rfc4493),
[Android BiometricPrompt](https://developer.android.com/reference/android/hardware/biometrics/BiometricPrompt),
[Android Keystore](https://developer.android.com/privacy-and-security/keystore).

## Validation

Conversation extension checks cover phrasing, clarification scope and expiry, model
candidate validation, result formatting, controller cleanup, confirmation preferences,
and delivery/capture guards. Build-specific counts and APK evidence are recorded
with the corresponding validation run.

The SESAME tests use public cryptographic vectors, fake HTTP calls, fake clocks,
in-memory stores, and a Robolectric file-store fixture with an injected AES-GCM cipher.
They do not use a real API key, contact CANDY HOUSE, or operate a lock.

Targeted host test command:

```sh
./gradlew --no-daemon --max-workers=2 \
  -Dorg.gradle.jvmargs="-Xmx4096m -XX:MaxMetaspaceSize=1024m -Dfile.encoding=UTF-8" \
  -Pkotlin.compiler.execution.strategy=in-process \
  -Plami.allowMissingQairt244Jni=true \
  :app:testStandardDebugUnitTest --tests 'io.github.ninbyo02.lami.sesame.*'
```

### Conversation extension host validation (2026-12-15)

The integrated Standard Debug build completed with the full QAIRT 2.50, Laya, and
Supertonic GPU6 runtime configuration. The app APK, Android test APK, and matching
GenieX companion APK were built; no device instrumentation or physical lock command
was used for this extension's automated validation.

| Check | Result |
| --- | --- |
| SESAME host tests, including preferences and result ownership | 136 passed |
| Delivery, live capture, turn-taking, inference, and TTS host tests | 83 passed |
| Combined selected host tests | 219 passed; 0 failures, errors, or skipped tests |
| App and Android test APK builds | Successful |
| Strict QAIRT and Laya APK gates | Passed |
| Native libraries compared with the previously installed build | All 139 preserved; no additions, removals, or changes |
| Existing assets and service entries | All 117 preserved |
| App package and signing certificate | Match the installed main application |
| Updated APK installation and on-device conversation flow | Pending device reconnection |

The preserved update APK is
`app/build/sesame-conversation/lami-sesame-conversation.apk`, with SHA-256
`7176b62e65243507c97a45b82255b8220aeb92bdc9468295650ddc0c04d870dd`.
The corresponding `apk-verification.json` and `build-record.json` retain the selected
test suites, payload comparison, and stable-source check. Host tests use simulated
responses and do not establish real lock, biometric UI, or microphone behavior.

### Initial integration host validation results (2026-12-14)

The complete Standard Debug unit suite, lint, app APK, and GenieX engine APK builds
completed successfully with Java 21, two Gradle workers, and an 8 GiB Gradle heap.

| Check | Result |
| --- | --- |
| Full app unit suite | 4,663 tests: 4,657 passed, 6 skipped, 0 failures/errors |
| SESAME tests (six classes) | 71 passed, 0 skipped/failures/errors |
| Standard Debug lint | 0 errors; project-wide warnings/hints remain |
| Standard Debug app APK | Built successfully |
| GenieX engine Debug APK | Built successfully |
| Real SESAME API / phone / physical lock | Not exercised |

Lint reports `GetInstance` for the AES/ECB primitive inside RFC 4493 CMAC. That
single-block primitive is used only to compute the protocol MAC; stored credentials
use AES-GCM. The cryptographic tests include the RFC's published CMAC vectors.

The combined validation used `-Plami.allowMissingQairt244Jni=true` and the tasks
`:app:testStandardDebugUnitTest :app:lintStandardDebug :app:assembleStandardDebug
:geniex-engine:assembleDebug`. It does not validate a complete NPU distribution.

Physical lock behavior, the user's actual API permissions, Android Keystore hardware
behavior, and device biometric/PIN lifecycle behavior are not established by host
unit tests. A supervised device check remains a separate step.

## Not included in this version

Multiple locks, BLE/local offline operation, automatic arrival/departure actions,
scheduled or autonomous unlocking, background status polling, widgets, official
SESAME MCP integration, and physical commands from WAV-only input are outside this
implementation. Remote operation depends on the official cloud API and the user's
network/bridge setup.
