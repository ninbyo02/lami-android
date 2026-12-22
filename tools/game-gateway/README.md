# LAMI Game Gateway (experimental, Bedrock adapter)
A separate, non-root container. Does not mount, modify or restart any Minecraft world/server, and does **not** join a game on boot. Default mode is mock, for protocol verification only. Do not point it at a production world during evaluation.

## NAS deployment prerequisites
- Synology Container Manager, x86-64 for RakNet; Node 24/glibc >= 2.34 supplied by the image. NetherNet may work on ARM but this image was not tested there.
- Match the BDS build and transport to the pinned bedboo's supported versions: https://levimc.org/bedboo/reference/versions/
- Keep the existing server unchanged. Create an isolated test BDS with a new world and no shared volume, ports or database. Do not configure a production target until approved.
- The image includes upstream LGPL-3.0 bedboo from a pinned Git commit. It is not an official Mojang client. The base tag and dependency install are not yet fully reproducible.

## Local mock check
```sh
node --test tools/game-gateway/gateway.test.mjs
cd tools/game-gateway
umask 077
cp .env.example .env
# Replace LAMI_TOKEN in .env with output of openssl rand -hex 32.
docker compose -p lami-game-gateway-test up --build -d
docker compose -p lami-game-gateway-test logs gateway
```
Loopback port 8787 is independent of BDS. No public port or Docker socket is exposed. For Android, create a **trusted HTTPS** reverse proxy (e.g. Synology DSM) to 127.0.0.1:8787, restricted to the LAN/VPN, using a certificate the phone trusts. Never expose the plain HTTP bearer token across LAN/public Internet; do not disable certificate validation. Do not commit .env or cached credentials. The UI does not persist the key.

## Account preparation
For a real authenticated server, create a dedicated Microsoft/Xbox player account with Minecraft entitlement (see https://levimc.org/bedboo/guide/connecting). Do not reuse the user's player account. No PC game executable is required by bedboo. Exact entitlement/platform requirements need an actual sign-in verification.
Set BDS_AUTH=microsoft and BDS_USERNAME to the dedicated account name in the private .env. First-time operator login can be performed interactively:
```sh
docker compose -p lami-game-gateway-test run --rm gateway node auth.mjs
```
This caches credentials in the separate auth volume and does not join a BDS. Follow the device-code prompts yourself. The helper is experimental and has not been tested against a real Microsoft account. Never send passwords, codes or cache files to LAMI. The gateway never accepts credentials via Game API. Treat the auth volume like credentials.

For a **separate** offline test BDS only, use LAMI_ALLOW_BEDROCK=yes, LAMI_ISOLATED_TEST=yes, BDS_AUTH=offline, LAMI_MODE=bedrock with explicit BDS_HOST, BDS_PORT, BDS_VERSION, BDS_TRANSPORT and BDS_USERNAME. Do not change an existing server's auth, allowlist, transport, operator status or cheats. For regular use keep Microsoft auth enabled; use a normal allowlisted player if needed.

## Android verification
Open chat drawer → ゲーム Gateway（試験）. Enter HTTPS base URL and token. Connect explicitly, observe the state, execute `move` with `{"direction":"forward","durationMs":500}`, and inspect action status. Ordinary text chat uses `{"message":"Hello"}`. No slash commands, arbitrary JS, privileged operations, digging, or inventory mutations through this release. Close disconnects the bot. A 20 s idle lease disconnects abandoned sessions; actions are bounded and cooperatively cancelled. Chat delivery is merely submitted, not confirmed. A lost connection never triggers another mutation automatically.

Protocol: authenticated POST /v1/game. Connect returns protocol/session; per-session getCapabilities, observe, execute (idempotency ID), getActionStatus, getEvents, cancel, close. Android's RemoteGameApi implements the existing GameApi and passes actions through GameAgentTools. This release exposes a **manual test console**; model tool registration, persistent background voice/play, follow/pathfinding and full survival gameplay are not yet enabled. Do not use in public/third-party servers without permission.

## Verification — 2026-12-21
On Ubuntu/x86-64, the container built successfully; Node 24.24.0 loaded
`bedboo.createBot`. Two mock protocol tests passed on the host and inside a
network-disabled container. An official BDS 1.26.63.1 was downloaded into a
new temporary PC directory and run with a dedicated internal-only Docker
network, no published ports and a newly generated test world. Both RakNet and
NetherNet passed the live smoke: connect/spawn, observation with HP 20, forward
movement for 1 s (x/z displacement 4.317 blocks), chat submission and disconnect.
BDS logs verified player join, spawn and disconnect. RakNet emits a BDS transport
warning despite successful operation; prefer the existing server's transport.
No real Microsoft sign-in was performed. The test containers and networks were
removed. NAS deployment, real account authentication, Android UI and background
operation are not claimed as verified by this result. The production server
was never a target. Re-run `node smoke-bedrock.mjs` from the running test gateway
only with a separately created offline BDS, `LAMI_ISOLATED_TEST=yes` and an
internal network. The script mutates only the disposable test world.
