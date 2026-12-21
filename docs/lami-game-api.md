# LAMI Game API v1 (experimental)

A session-scoped engine-neutral Kotlin API and a first HTML adapter. One game,
one browser client and one outstanding action. Regular HTML mode remains read-only.

## Try the bundled maze on Android

On a completed HTML code card choose **ゲームAPI検証（迷路）**. Open the browser,
then return to LAMI, choose **ゲーム操作**, select `move` and enter
`{"direction":"down"}`. Execute and inspect action status and observations.
Repeat down, down, right, right, down, down, right, right from the start to win.
The notification's stop action also closes the game transport.

## Author a compatible HTML game

Include `<script src="lami-game.js"></script>` in the self-contained HTML; choose
**LAMIゲームAPIで実行** (ordinary browser/sensor mode doesn't expose the SDK).
Example:

```js
let x = 0;
const session = await LamiGame.start({
  capabilities: [{name: "move", description: "Move right",
    parameters: {direction: {enum: ["right"]}}}],
  observe: () => ({x}),
  execute: (name, args, signal) => {
    if (signal.aborted || name !== "move" || args.direction !== "right")
      throw Error("Invalid action");
    return {x: ++x};
  }
});
// session.emit({type:"changed"}); await session.stop();
```

Capabilities describe actions dynamically; names are allowlisted by the native
session, while each game validates its action-specific arguments and rules.
GameAgentTools is the narrow dispatcher for model adapters. The first release
provides a manual native control console and deterministic end-to-end browser
test, not autonomous LLM/chat tool registration or Minecraft connectivity.

## Contract and boundaries

- Browser connects using a random client identifier; native API exposes
  getCapabilities, observe, execute, getActionStatus, getEvents, cancel, close.
- Dispatch is once-only; terminal states succeeded/failed/cancelled. A running
  cancellation is cooperative and does not undo already completed side effects.
  If the browser becomes stale (15 seconds), outstanding action status is failed
  with outcome unknown; no automatic action retry. Reopen game if disconnected.
- Polling 200ms in foreground; background browser throttling may interrupt play.
  Native API results are JSON data (not trusted instructions).
- A dedicated ephemeral loopback port and unguessable page path isolate the
  explicit game from ordinary HTML. POST requires exact Host, same Origin,
  JSON, a custom header and bounded Content-Length. No file/Android API exposure.
  Session stop closes the server. Only run games you trust: the browser game
  controls its own observations and actions; no OS privileges are granted.
- No arbitrary JS evaluation, automatic Minecraft access, model-generated
  execution of unrestricted shell commands, or persistence of active actions.

## Verification

`python3 scripts/local_ci.py quick --tests '*GameApiTest*' --tests '*LoopbackHtmlServerTest*'`
contains state, cancellation, stale client, transport boundary, and actual
headless Chrome/Chromium maze play (browser test skips when unavailable).
Use the normal `python3 scripts/local_ci.py pr NUMBER` merge gate.

## Remote Bedrock gateway (experimental)
See [container build and manual verification](../tools/game-gateway/README.md).
The remote adapter implements the same GameApi; explicit connection via the
chat drawer requires HTTPS (except loopback). Existing HTML sessions are unchanged.
