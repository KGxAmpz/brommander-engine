# Brommander bridge (`Mage.Brommander`)

This module is the Brommander bridge, merged into the **Brommander Engine**
fork (`KGxAmpz/brommander-engine`) next to the upstream XMage modules it
embeds. Build it from the fork root with
`mvn -pl Mage.Brommander -am -DskipTests install` (or from the main repo with
`scripts\setup_env.ps1`). It embeds the fork's rules engine
(`org.mage:*:1.4.64`, based on XMage) in the same JVM as a local WebSocket
server and does **not** use the XMage server, Jetty or JBoss.

Players run the prebuilt runtime shipped in the main repo at
`bridge/dist/brommander-bridge-runtime.zip` (built locally with
`scripts\build_bridge_runtime.ps1` or published by the `Brommander bridge
runtime` GitHub Actions workflow on `brommander-*` tags). No JDK, Maven or
`engine/` checkout is needed on player PCs - see "Run the bridge" below.

## Current status

| Piece | State |
| --- | --- |
| XMage engine fork (`Mage.Brommander` sibling modules, `org.mage:*:1.4.64`) | works |
| `BridgeServer` + `BridgeSession` - `HumanPlayer` vs `ComputerPlayer7` on a `GAME` thread, JSON over localhost WebSocket | works |
| `BridgeSelfTest` - scripted WebSocket human plays a full XMage duel to game over | works for the bundled decks |
| `PassClockTest` + `XCostPlayableTest` - shared pass clock lock-order/timing self-test and the X-cost playable filter (`{X}` spells are offered only when X >= 1 is payable) | works |
| `PodCryptoTest` + `PodCrypto` - room-key proofs, key derivation, AES-256-CBC + HMAC-SHA256 frames | works; vectors cross-checked by `godot/tests/test_pod_crypto.gd` |
| `PodServer` + `PodSession` - online pod: 2-4 `HumanPlayer` seats in `CommanderFreeForAll`, up to 4 spectators (public state only), encrypted invite protocol, lobby, per-seat state and query routing | works; `PodSelfTest 2/3/4` each play a full game to a winner with 0 protocol errors and 0 hand leaks |
| `PodDeckImport` - lobby deck import from public Moxfield links or pasted decklists, validated against XMage | works; covered by `PodDeckImportTest` and `scripts\run_pod_deck_upload_ui_test.ps1` |
| Automatic internet relay (`scripts/pod_relay.ps1`, tested by `scripts/run_pod_relay_test.ps1`) | works; Cloudflare Quick Tunnel puts a public `wss://` address first in the invite with LAN/UPnP/Tailscale fallbacks, and the full pod protocol test runs over it |
| Godot `XMageDuelScreen` + `BridgeClient`, `PodClient` / `PodScreen` / `PodDuelScreen` / `PodTableScreen` | works; verified by `scripts/run_xmage_bridge_test.ps1`, `run_pod_test.ps1`, `run_pod_host_ui_test.ps1`, `run_pod_table_ui_test.ps1`, `run_pod_spectate_ui_test.ps1`, `run_pod_deck_upload_ui_test.ps1` and `run_p2p_test.ps1` |
| Automatic bridge launch from Godot (`scripts/start_bridge.ps1`; bundled runtime + auto-downloaded Temurin JRE 21 when no Java 17+ is installed) | works |
| `DeckCheck` - XMage import check for bundled decks (`Yuna_Liv`, `Prosper_KG`, `Ranar_Rainbow`, `Oloro_Raussie`) | works |

The old in-Godot local interim duel engine and the `HeadlessSpike` prototype are
archived under `archive/` and are no longer part of the bridge or client.

## Run the bridge

Easiest on Windows: **do nothing** - open **Brommander Live Duel** or **Host a Pod**
in Godot. The client first tries `ws://127.0.0.1:8765`, then automatically runs
`scripts/start_bridge.ps1`, waits for the card database scan, connects, and
terminates the auto-started bridge when you leave the screen.
`scripts/start_bridge.cmd` is a double-clickable wrapper around the same
script; `BROMMANDER_BRIDGE_NO_AUTOLAUNCH=1` turns auto-start off.

**Actionable playables.** `BridgeJson.state(..., includePlayable=true)` fills `playableObjects` from the priority player's legal spells, land plays and non-mana activated abilities only; mana abilities (tapping lands/mana rocks for mana) are excluded because they are not priority actions and are handled by the mana payment flow. That keeps auto-pass working once lands are on the battlefield. X-cost spells must also be payable at X >= 1 to appear: Walking Ballista (`{X}{X}`) and other X spells are dropped while only X=0 would be affordable, because XMage marks them playable at X=0 even with an empty mana pool (`BridgeJson.xCostAffordable`, tested by `XCostPlayableTest`).

**Priority steps.** The bridge configures every `HumanPlayer` seat with all priority steps enabled (`BridgePlayers.userData()`: Upkeep, Draw, Begin Combat, End Combat, End Step and the main/combat steps) instead of XMage's default skip list, so the Godot client receives every priority window where a player could legally act. XMage's defaults silently bypassed End Step and Begin Combat even when the player held a legal instant; now the client's auto-pass modes (SMART / STRICT / OFF) decide which windows to skip.

**Stack abilities.** For a `StackAbilityView`, the JSON stack item carries `isStackAbility`, `abilityType`, `sourceName` and `sourceCard{}` (the viewer-visible source card view) so the client can hover-show the actual source card and ability text; XMage's view itself names every ability object "Ability". `targets[]` holds card/permanent/player/stack UUIDs for targeted spells and abilities.

### Self-contained runtime (players need no JDK or Maven)

The main repo ships `bridge/dist/brommander-bridge-runtime.zip` (~74 MB): the
compiled bridge classes plus all 33 runtime jars (XMage 1.4.64, Gson,
Java-WebSocket and transitive dependencies). `start_bridge.ps1` uses it by
default:

- if the PC already has Java 17+ (JAVA_HOME, Eclipse Adoptium, Program Files,
  PATH, ...), that runtime is reused;
- otherwise the first start downloads Temurin JRE 21 once (~50 MB) from the
  Adoptium API into `%LOCALAPPDATA%\Brommander\jre-21`;
- the runtime ZIP is unpacked once per archive hash into
  `%LOCALAPPDATA%\Brommander\bridge-runtime\<hash>` and `BridgeMain` is launched
  directly with `java -cp classes;lib\*` - no JDK, Maven, `engine/` checkout or
  `~/.m2` repository is needed on player PCs.

So a fresh PC can host a pod or play Brommander Live Duel after `play.cmd`, needing
internet only for the one-time Godot (~76 MB), Java (~50 MB) and card art
downloads. Developers who edit the Java sources either run
`scripts\build_bridge_runtime.ps1` to rebuild the ZIP (compile + bundle, then
commit the new archive), or pass `-MavenOnly` to `start_bridge.ps1` to use the
Maven build path below.

Manual start (uses the bundled runtime, shows the bridge log in the console):

```powershell
# from the repository root
powershell -ExecutionPolicy Bypass -File scripts\start_bridge.ps1
# or double-click scripts\start_bridge.cmd
# rebuild the shipped runtime ZIP after changing Java code:
powershell -ExecutionPolicy Bypass -File scripts\build_bridge_runtime.ps1
```
Developer Maven start (`-MavenOnly`; needs JDK 17+ and Maven; default `ws://127.0.0.1:8765`, options: `--port N --data-dir PATH --ready-file PATH`):

```powershell
powershell -ExecutionPolicy Bypass -File scripts\setup_env.ps1   # once, clones pinned fork + builds ~/.m2
# from the main repo root (so the default godot/data deck path resolves):
$env:JAVA_HOME = 'C:\Users\kyleg\AppData\Local\Programs\Eclipse Adoptium\jdk-21.0.13.10002-hotspot'   # JDK 17+
C:\apache-maven-3.10.3\apache-maven-3.10.3\bin\mvn.cmd -q -f engine\Mage.Brommander\pom.xml compile exec:java `
  "-Dexec.mainClass=com.brommander.bridge.BridgeMain"
```

Wait for `BRIDGE_READY ws://127.0.0.1:8765`. Then in Godot: **Play Duel →
choose decks → Brommander Live Duel**. The bridge defaults its deck data directory to
`godot/data` when run from the main repo root (or `../godot/data` from a `bridge/` checkout).
In Maven mode the bridge checks that `org.mage:mage:1.4.64` is installed in the
local Maven repository and reports a clear error if `scripts/setup_env.ps1`
still needs to be run.

Self-tests (each starts its own server on a free port and exits 0/1). Every
bundled deck can be passed by id (`Yuna_Liv`, `Prosper_KG`, `Ranar_Rainbow`,
`Oloro_Raussie`). Default arguments are `Yuna_Liv` vs `Prosper_KG`:

```powershell
# from the main repo root (after scripts\setup_env.ps1)
# fast import check (card scan + XMage deck import only; ~15-20 s)
mvn -q -f engine\Mage.Brommander\pom.xml compile exec:java "-Dexec.mainClass=com.brommander.bridge.DeckCheck" "-Dexec.args=Yuna_Liv Prosper_KG Ranar_Rainbow Oloro_Raussie"
# scripted WebSocket human plays a whole game against the AI, then exits
mvn -q -f engine\Mage.Brommander\pom.xml compile exec:java "-Dexec.mainClass=com.brommander.bridge.BridgeSelfTest" "-Dexec.args=Yuna_Liv Prosper_KG"
```

Deck files are MTGJSON-style JSON; XMage names modal DFCs and adventure cards
by their front face (`Kabira Takedown`, `Gumdrop Poisoner`), which the Moxfield
importer in `tools/import_moxfield_deck.ps1` handles automatically.

Godot + bridge end-to-end tests:

```powershell
# starts BridgeMain itself on a free port, drives the live XMage screen through a game + rematch
powershell -NoProfile -ExecutionPolicy Bypass -File scripts\run_xmage_bridge_test.ps1
# no bridge pre-started: verifies Godot's automatic bridge launch + connect path
powershell -NoProfile -ExecutionPolicy Bypass -File scripts\run_xmage_bridge_test.ps1 -AutoStart
# windowed screenshots of the XMage screen:
powershell -NoProfile -ExecutionPolicy Bypass -File scripts\run_xmage_bridge_test.ps1 -Screenshot
```

## Online pod mode (`--pod`)

`BridgeMain --pod` starts `PodServer` instead of the solo `BridgeServer`. It binds
`--bind` (default `0.0.0.0`) and accepts up to `--max-seats` (2–4, default 4)
remote clients. The desktop app launches it through
`scripts/start_bridge.ps1 -Pod [-Port 8765] [-Bind ADDR] [-MaxSeats 2]
[-HostInfoFile FILE]` (the same script adds `-Background -ReadyFile ... -LogFile ...`
for hidden auto-start by the host UI).

`--host-info FILE` receives the **host-only secrets** once the server is up:

```json
{"v":1,"room":"<hex room id>","key":"<base64url 32-byte room key>","hostToken":"<base64url host token>","port":8765,"bind":"0.0.0.0"}
```

The host's Godot client reads that file, uses `room`+`key` to build the invite
code (which lists the host addresses, port, room id and key, but **never** the
host token) and connects to `ws://127.0.0.1:<port>` with `hostToken` to claim
host rights. Friends only ever get the invite code.

### Wire format and handshake

1. Plain WebSocket connect. The client's first text frame is plain JSON:

   ```json
   {"type":"auth","v":1,"room":"<room>","name":"Liv","nonce":"<b64url 16B>","proof":"<b64url HMAC>","token":"<optional seat token>","hostToken":"<host only>"}
   ```

   `proof = HMAC-SHA256(roomKey, "brm1-auth|" + room + "|" + base64url(nonce))`.
2. The server verifies the proof (constant-time), picks the seat, and answers in
   clear with `{"type":"auth_ok","v":1,"seat":0,"isHost":true,"name":"Liv",
   "token":"<seat token>","nonce":"<b64url 16B server nonce>",
   "proof":"<b64url server proof>"}`, or `{"type":"auth_error","code":"...",
   "message":"..."}` and closes. Server proof =
   `HMAC-SHA256(roomKey, "brm1-server|" + room + "|" + base64url(cnonce) + "|" +
   base64url(snonce))`.

A friend can also authenticate as a **spectator**: add `"spectate": true` to the
auth frame (same room-key proof; no seat, no seat token). The server accepts up to
`MAX_SPECTATORS = 4` watchers (`auth_error` `spectators_full` when all slots are
taken) and answers `auth_ok` with `"spectator": true, "seat": -1, "isHost": false,
`"token": ""`. Spectators never receive queries, prompts or hand cards; after auth
they may only send `ping` or `leave` (any other message gets `spectator_readonly`).
3. Both sides derive directional keys from `roomKey` and both nonces:
   `c2sEnc`, `c2sMac`, `s2cEnc`, `s2cMac` = `HMAC-SHA256(roomKey,
   "brm1-<dir>-<enc|mac>|" + base64url(cnonce) + "|" + base64url(snonce))`.
4. Every frame after `auth_ok` is the text `"brm1." +
   base64url(envelope)` where `envelope = seq(4, big-endian) || iv(16) ||
   AES-256-CBC/PKCS#7(plaintext JSON) || HMAC-SHA256(macKey, seq||iv||ct)`.
   Each direction has its own strictly increasing sequence number starting at
   0; a bad MAC, wrong sequence or bad padding makes the receiver reject (and
   the server closes with 4003).

The identical algorithm is implemented in `godot/scripts/bridge/PodCrypto.gd`
and checked against fixed Java vectors in `godot/tests/test_pod_crypto.gd`;
`PodServer.authError` waits briefly before closing so the client can show the
real reason.

### Pod messages (inside encrypted frames)

Client → server:

| Message | Fields | Notes |
| --- | --- | --- |
| `ping` | `time` | `pong` comes back encrypted |
| `set_profile` | `name?`, `deckId?` | lobby/finished only; `deckId` must resolve to `<data-dir>/<deckId>.json` or be an imported deck uploaded by **this seat** (`imported_<seat>_<n>`, which also sets the seat's `deckName`); changing deck clears ready |
| `set_ready` | `ready` | lobby only; needs a deck |
| `upload_deck` | `requestId`, `text` | lobby only: a public Moxfield link/id or a pasted decklist. The host's bridge fetches/checks it (`PodDeckImport`) and answers only to the uploading seat with `deck_upload_result`; the pick itself still goes through `set_profile` |
| `start_game` | — | host only; needs ≥2 connected seats, every connected seat on a deck and every non-host seat ready; also used for a rematch in the finished phase |
| `back_to_lobby` | — | host only; finished phase → lobby (ready flags cleared) |
| `abort_game` | — | host only; aborts the running game |
| `leave` | — | closes the connection |
| `response_uuid` / `response_boolean` / `response_string` / `response_integer` / `response_mana` | `queryId`, `value` | must carry the query id of **this seat's** pending query; stale / already answered → `stale_query`, another seat's id → `not_your_query` |
| `player_action` | `action` | XMage `PlayerAction` for this seat |
| `concede` | — | concede as this seat |
| `request_zone` | `requestId`, `zone` | `library` only, seats only: answers **this seat** with `zone_snapshot` containing its own remaining library cards sorted by name (physical order hidden). Other zones → `ok:false`; spectators get `spectator_readonly` |
| `request_resync` | - | seats only: replays `state`, the pending `query` and any running `pass_timer` snapshot to this seat (the Resync watchdog) |
| `restart_game` | - | host only, playing phase: aborts the game and immediately starts a fresh same-decks game with the connected seats |
| `concede_seat` | `seat` | host only: concedes a disconnected seat (`setConcedingPlayer` + wakes the parked priority/choosing human so XMage runs `checkConcede` on the game thread immediately); connected seats are refused |
| `request_rewind` | optional `turns` (`0` = start of the current turn, `1` = start of the previous turn, default `1`) | seats only: asks every connected seat to approve an XMage rollback to the start of the current turn (`0`, always available) or the previous player's turn (`1`, refused before turn 2); request/vote/result copy follows the mode (`Undo turn requested` / `Rewind turn requested`) |
| `rewind_vote` | `requestId`, `approve` | seats only: vote on the open rewind request; all connected seats approving executes the rollback, any decline cancels it |

Server → client:

- `lobby` - `{room, phase: "lobby"|"playing"|"finished", maxSeats, yourSeat, seats:[{seat, name, deckId, deckName, ready, connected, isHost}], spectators?}` (rebuilt per seat, sent on every change; `deckName` is set for imported decks and empty for bundled decks; spectators get `yourSeat: -1` and the current `spectators` count)
- `game_started` - `{gameId, yourSeat, yourPlayerId, yourName, yourDeck, yourDeckName, seats:[{seat, name, deckId, deckName, playerId}]}`; for spectators: `{gameId, spectator: true, yourSeat: -1, yourPlayerId: "", yourName: "Spectator", yourDeck: "", yourDeckName: "", seats: [...]}`
- `state` - `{state: {...}}` board snapshot built from this seat's `GameView` (same shape as the solo state; `myHand` only ever contains this seat's hand). Spectators get public state only: one seat's view with `myHand: []`, `humanPlayerId: ""`, `spectatorView: true`, no playable objects and no mana sources
- `query` — the solo query shapes, with `state` attached for this seat
- `log` - XMage log lines (`level`, `message`) broadcast to every connected seat and spectator
- `game_over` - `{ended, turns, yourSeat, yourPlayerId, winnerPlayerId, winnerName, winnerSeat, youWon, resultText, state?}` sent individually to each seat; spectators get one `{spectator: true, yourSeat: -1, yourPlayerId: "", youWon: false, ...}` message with the winner fields and the public final state
- `seat_status` - `{seat, name, connected}` during a game
- `rewind_request` - `{requestId, turns, requesterSeat, requesterName, message}` sent to connected seats when someone asks to rewind
- `rewind_result` - `{requestId, approved, reason, turns?, declinedBySeat?, declinedByName?}` sent to connected seats when the vote passes, is declined or times out (45 s)
- `zone_snapshot` - `{requestId, zone, playerId, ok, cards?[{card}], error?}` - answer to one seat's `request_zone("library")`, sent only to that seat (never broadcast, never to spectators or other seats); `cards` is the seat's remaining library sorted case-insensitively by name, tie-broken by id, so the physical top-to-bottom order is never exposed
- `deck_upload_result` - `{requestId, ok, message, deckId?, name?, commander?, colors?, source?, sourceUrl?, total?, lands?, creatures?, other?}` sent only to the seat that asked
- `error` — `{code, message}`

### Pod rules and lifecycle

- `PodSession` builds a real `CommanderFreeForAll` with
  `MultiplayerAttackOption.MULTIPLE`, `RangeOfInfluence.ONE`, the default
  Commander rules with one free mulligan then London mulligans (`LONDON.getMulligan(1)`), 40 starting life and 7 cards. Seats sit in lobby order;
  the starting player is chosen at random; `stopOnTurn = 80` is a safety valve.
  Every seat is a `HumanPlayer` with the default `UserData`.
- All seats are prompted independently: each query gets its own id and is
  tracked per player, so several players can be deciding at the same time
  (e.g. simultaneous triggers or each player's mulligan) without blocking each
  other. The game thread blocks only on the seat whose decision is awaited.
- Disconnecting in the lobby frees a non-host seat immediately (the host seat
  stays reserved). Disconnecting during a game keeps the seat and its token:
  re-authenticating with `"token"` rebinds the connection and replays
  `game_started`, the current state and any still-pending query.
- After `game_over` the server moves to phase `finished` (seats, decks and
  tokens kept) and broadcasts the lobby; the host can `start_game` again for a
  rematch or `back_to_lobby`.

- Spectators (`MAX_SPECTATORS = 4`) are independent of seats: they do not count
  toward `maxSeats`, cannot ready up, start or answer anything, and leaving never
  disturbs the lobby or the game. `PodSession.publicState()` builds their state from
  the first seat's XMage `GameView` (so XMage's visibility rules apply) with `myHand`
  emptied and no playable objects / mana sources, and the same message goes to every
  watcher on each state tick. A spectator joining mid-game gets `game_started` plus
  the current public state; spectators receive the log, `game_over` (one neutral
  message: `youWon: false`, winner fields, public final state) and the lobby
  broadcasts, so they follow a rematch started by the host.

### Pod tests

```powershell
# from bridge/
mvn -q compile exec:java "-Dexec.mainClass=com.brommander.bridge.PodCryptoTest"
# scripted host + joiners play a whole CommanderFreeForAll over the encrypted protocol
# (arg = 2, 3 or 4 players; each plays a full game to a winner: about 30 s / 75 s / 110 s with scan)
mvn -q compile exec:java "-Dexec.mainClass=com.brommander.bridge.PodSelfTest" "-Dexec.args=2"
# lobby deck import: pasted decklists, Moxfield JSON + live fetch, every validation rule, XMage re-import
mvn -q compile exec:java "-Dexec.mainClass=com.brommander.bridge.PodDeckImportTest" "-Dexec.args=live"
# from the repo root:
powershell -NoProfile -ExecutionPolicy Bypass -File scripts\run_pod_test.ps1           # Godot PodClient <-> PodServer
powershell -NoProfile -ExecutionPolicy Bypass -File scripts\run_pod_host_ui_test.ps1    # Home -> Host a Pod -> lobby -> game -> drop/reconnect -> leave
powershell -NoProfile -ExecutionPolicy Bypass -File scripts\run_pod_table_ui_test.ps1   # 3-player pod: host + 2 guests -> PodTableScreen
powershell -NoProfile -ExecutionPolicy Bypass -File scripts\run_pod_spectate_ui_test.ps1        # spectator mode: PodScreen Spectate -> read-only table -> rematch
powershell -NoProfile -ExecutionPolicy Bypass -File scripts\run_pod_deck_upload_ui_test.ps1                    # lobby deck import: paste + live Moxfield link -> game
```

Current limits: `PodScreen` launches the host bridge with `-MaxSeats 4`; the host can
start once at least one other seat has a deck and is ready (2-4 players). 2-seat pods
use the duel table (`PodDuelScreen`); 3-4 seat pods use `PodTableScreen`, which shows
one panel per opponent (strip with name, life, hand count, acting/turn/target tags +
their creatures and other permanents) above your own board, hand, command zone, stack
and prompt sidebar. Every XMage table has a hover-to-zoom card preview (hand, command
zone and all boards). 3-player pods are verified through the UI
(`run_pod_table_ui_test.ps1`: two guests join, all three seats reach turn 1, no hand
leaks, hover preview checks); 4 players use the same layout with three opponent panels
and have not been run end-to-end through the UI in a test yet. The scripted Java
`PodSelfTest 2`, `3` and `4` each play a full game to a winner with 0 protocol errors
and no hand leaks; its scripted seat attacks every turn, declines optional loops and
aborts a runaway client instead of hanging.

The Godot host lobby additionally performs UPnP port mapping (`UPNP` class on a worker
thread, 2-hour lease, removed when the pod ends) and adds the router's public address
to the invite; the bridge itself never opens router ports. A Reconnect button on the
duel screen uses the seat token against `PodSession.sendReconnect()`. Lobby deck import (`PodDeckImport` + `upload_deck` in `PodServer`): a public Moxfield
link (fetched by the host's bridge from `https://api.moxfield.com/v2/decks/all/<id>`,
never by a guest's app) or a pasted decklist is resolved against the host's XMage card
database and checked as a Commander deck: exactly 100 cards (1 commander + 99, or a
legal partner pair + 98), legendary-creature / "can be your commander" commander (and
for two commanders a legal partner pair checked with XMage's own partner validators:
Partner, Partner with, friends forever, Choose a Background, Doctor's companion),
singleton (basic lands and "any number of cards named ..." cards excepted), no commander
in the 99, every card's color identity inside the commander's (or both commanders')
combined colors, and no card on the Commander ban list - the final legality check runs
XMage's own `mage.deck.Commander` validator. The checked deck is written to
`%TEMP%/brommander_pod_decks_<room>/imported_<seat>_<n>.json` in the same MTGJSON-ish
shape as the bundled decks (partner decks carry both cards in `data.commander`),
re-imported once through XMage to prove it reads back as 99 + 1 (or 98 + 2), kept only
for this pod (deleted when the seat leaves the lobby, when the seat imports a newer
deck, and on bridge shutdown; leftover folders older than 12 hours are swept on the
next import) and only the seat that uploaded it can select its id (`set_profile` checks
ownership). Spectators are supported (up to 4 per pod, public state only): `scripts/run_pod_spectate_ui_test.ps1` covers joining as a spectator, the read-only table, hand privacy, the spectator limit, the neutral result overlay and following a rematch.

`PodServer.sendEncrypted()` holds the per-connection lock across encrypt **and** send,
so concurrent broadcasts (e.g. two guests authenticating at once) keep their sequence
numbers in wire order.

## Protocol (JSON text frames, one client / one game)

Client → server:

| Message | Fields | Effect |
| --- | --- | --- |
| `start_game` | `humanDeck`, `aiDeck` (ids like `Yuna_Liv`, `Prosper_KG`, `Ranar_Rainbow`, `Oloro_Raussie` or `.json` paths) | starts a fresh game (allowed after the previous one ended) |
| `response_uuid` | `queryId`, `value` | answers a target/ability/priority/attackers/blockers/mana-source pick |
| `response_boolean` | `queryId`, `value` | answers ASK/mulligan/amount confirmations, Done/Cancel, piles, block skip |
| `response_string` | `queryId`, `value` | answers choices (`""` cancels optional choices), `"special"` for All-Attack/special mana |
| `response_integer` | `queryId`, `value` | answers AMOUNT |
| `response_mana` | `queryId`, `value` (`WHITE`/`BLUE`/`BLACK`/`RED`/`GREEN`/`COLORLESS`/`GENERIC`) | spends floating mana from the pool |
| `player_action` | `action` (e.g. `PASS_PRIORITY_UNTIL_STACK_RESOLVED`, `PASS_PRIORITY_UNTIL_TURN_END_STEP`) | XMage `PlayerAction` skip/pass requests |
| `pass_intent` | `queryId` | asks the bridge to hold this step-ending auto-pass behind the shared pass clock (4 s default; `BROMMANDER_PASS_CLOCK_MS` overrides for tests). Rejected as `stale_query` if the query is not pending |
| `pass_hold` | `queryId` | any seated player (pod): cancel the running countdown without ever delivering the held pass, so the held seat keeps its priority prompt |
| `concede` | — | asks XMage to concede the human seat |
| `request_zone` | `requestId`, `zone` | `library` only: answers with `zone_snapshot` of the human's remaining library sorted by name (order hidden); any other zone → `ok:false` |
| `request_resync` | - | replays the current `state`, the pending `query` and any running `pass_timer` snapshot |
| `rewind_turn` | optional `turns` (`0` = Undo This Turn, `1` = Rewind Previous Turn, default `1`) | solo: rolls back through XMage's turn-boundary snapshots (`rollbackTurnsAllowed` + `rollbackTurns(turns)`); `0` restores the start of the current turn (turn number unchanged), `1` the start of the previous player's turn (refused before turn 2) |
| `stop_game` / `ping` | — | aborts the active game / keepalive |

`queryId` should be the `id` of the current query; stale IDs are rejected with
an `error` message instead of applying to the next decision.

**Shared pass clock.** When a client is about to auto-pass and that pass would
end the step (nothing on the stack and every other active seat has already
passed - each player in `state` carries `passed`), it sends `pass_intent`
instead of answering. `PassClock` holds the pass for **4 s** by default
(`BROMMANDER_PASS_CLOCK_MS` overrides; the automated P2P runner uses 300 ms),
broadcasts `pass_timer` frames to every seat and spectator, and delivers the
boolean pass itself when the timer fires (`phase: "fired"`). `pass_hold`
cancels the timer (`phase: "cancelled", reason: "hold", heldBy: seat`) and
never delivers the pass: the pending query stays open for that seat. Any real
answer, pass-ahead `player_action`, new query, concede, game over, disconnect
or shutdown also cancels the timer. `PassClock` never calls `hasQuery`/`deliverPass` while holding its monitor and the pod answer path cancels the clock only after releasing `queryLock`, so the timer can never deadlock an answer. `hello` (solo) and `auth_ok` (pod, seats
and spectators) advertise `passClock: true`.

Server → client:

- `hello` — `{protocol:1, name, status, passClock:true}`
- `game_started` — `{gameId, humanPlayerId, aiPlayerId, humanDeck, aiDeck, paths}`
- `state` - `{state: {...}}` board snapshot built from this seat's `GameView` (same shape as the solo state; `myHand` only ever contains this seat's hand). Spectators get public state only: one seat's view with `myHand: []`, `humanPlayerId: ""`, `spectatorView: true`, no playable objects and no mana sources
- `query` — `{id, queryType, message, options, responseType, ...payload, state}`; see below
- `log` - XMage log lines (`level`, `message`) broadcast to every connected seat and spectator
- `game_over` — `{ended, turns, winnerPlayerId, winnerName, humanWon, resultText, state}`
- `pass_timer` — `{phase: running|fired|cancelled, seat, playerId, queryId, durationMs, remainingMs?, heldBy?, reason?}`: shared step-ending auto-pass countdown frame, broadcast to every seat and spectator (cancelled on any answer / action / new query / hold / concede / shutdown)
- `zone_snapshot` — `{requestId, zone, playerId, ok, cards?[{card}], error?}`: answer to `request_zone("library")`, sorted by name (tie-broken by id) so the physical library order stays hidden; not sent unless requested
- `error` — `{code, message}`

### State snapshot

`state` (also attached to every `query`) is built on the XMage game thread from
a live `GameView`:

- `turn`, `phase`, `step`, `activePlayerId`, `priorityPlayerId`, `choosingPlayerId`, `gameOver`, `gameId`, `humanPlayerId`
- `players[]`: `id`, `name`, `controlled`, `isHuman`, `life`, `libraryCount`, `handCount`, `isActive`, `hasPriority`, `passed` (passed in the current priority round, used for the shared pass clock), `manaPool{white,blue,black,red,green,colorless}`, `counters`, `battlefield[]`, `graveyard[]`, `exile[]`, `command[]`
- cards/permanents: `id` (UUID), `name`, `manaCost`, `manaValue`, `typeLine`, `power`, `toughness`, `rules`, `rulesText`, `isCreature/isLand/isArtifact/...`, `isToken`, `isFaceDown`, `counters[]`, `targets[]`; permanents add `tapped`, `damage`, `summoningSickness`, `controllerId`, `isCommander`, `attachments` (IDs attached to this permanent), `attachedTo` (host permanent/player UUID when this permanent is attached) and `attachedToPermanent`
- `myHand[]`, `stack[]` (bottom→top with `stackId`, `controllerId`, `isTop`, `targets`; ability items add `isStackAbility`, `abilityType`, `sourceName`, `sourceCard{}`), `combat[]` (defender, attackers, blockers, blocked)
- `playableObjects{}` - included for priority `SELECT` queries: objectId -> `{zone, kind:land|spell|ability|play, count, abilityNames, abilityIds}`. Actionable plays only: castable spells, playable lands and non-mana activated abilities. Mana abilities (`ManaAbility` - tapping lands/mana rocks) are excluded so an empty map means "nothing you can act with"; mana payment uses `manaSources` instead. X-cost spells are listed only when the fixed cost plus one X is covered by the available mana (`BridgeJson.xCostAffordable`), so Walking Ballista is not offered with an empty pool.
- `manaSources[]` — included for `PLAY_MANA` queries: human-controlled permanents with usable mana abilities: `{id, name, tapped, isLand, isArtifact, isCreature, isToken, isCommander, abilities:[{id, rule, mana:[{white,blue,black,red,green,colorless,generic,any}], manaTypes:[...]}]}`

### Query shapes

`queryType` corresponds to XMage's `PlayerQueryEvent.QueryType`:

- `ASK` → message, `leftButton`/`rightButton` (`true`/`false` response; mulligan: left Mulligan `true`, right Keep `false`)
- `SELECT` with `responseType`: `priority` (click playable object UUID, or `response_boolean false` to pass), `attackers` (`possibleAttackers`, `specialButton` → `response_string "special"` or attacker UUID / boolean done), `blockers` (`possibleBlockers` → blocker UUID or boolean skip)
- `PICK_TARGET` → `targets[]`, `targetInfo[{id,kind,name,...}]`, optional `cards[]`/`perms[]`, `chosenTargets[]`, `required`; UUID adds/removes a target, boolean false finishes/skips when not required
- `PICK_ABILITY` / `CHOOSE_ABILITY` → `abilities[{id, sourceId, name, rule, ...}]`; UUID of an ability
- `CHOOSE_MODE` → `modes[{id,label}]`; UUID of a mode
- `CHOOSE_PILE` → `pile1[]`, `pile2[]`; boolean `true` = pile 1, `false` = pile 2
- `CHOOSE_CHOICE` → `choiceKeys[]`, `choiceLabels[]`, `keyChoice`, `required`, `manaColorChoice`, `special*`, `hintType`, `sortData`, `hintData`; string response (key for key choices, original choice for normal choices, `""` to cancel optional)
- `PLAY_MANA` → message + `state.manaSources`; UUID of the source object, boolean `false` to cancel, `"special"` for special mana actions, or `response_mana` for floating pool mana
- `PLAY_X_MANA` → boolean confirm
- `AMOUNT` → `min`, `max`; integer
- `MULTI_AMOUNT` → `messages[{message,min,max,defaultValue}]`, `defaults[]`, `defaultAnswer`; string of space-separated integers
- `PERSONAL_MESSAGE` → informational only (sent as `log`)

## Architecture notes

- XMage's `HumanPlayer` blocks on its `PlayerResponse` while the game thread
  waits; the bridge's WebSocket listener calls `setResponseUUID/String/Boolean/Integer/ManaType`
  from the connection thread to wake it, exactly like XMage's own server
  without JBoss/Jetty. `BridgeServer` tracks the current `queryId` so stale
  answers cannot leak into the next dialog.
- All `GameView`/query serialization happens on the `GAME ...` thread; sending
  frames is lock-guarded. Board `UPDATE` messages are coalesced (90 ms); every
  query carries a fresh state snapshot.
- `HumanPlayer` is given `UserData.getDefaultUserDataView()` (stops on main
  phases, attackers/blockers, new stack objects) and is attached to a
  `CommanderDuelMatch` so `PlayerView.getMatchPlayer()` works.
- The bridge is single-game/single-client for M1 and listens on `127.0.0.1`
  only. Disconnecting mid-game aborts the session; `start_game` after
  `game_over` starts a rematch. The planned online pod will switch to XMage's
  `CommanderFreeForAll` game type with several `HumanPlayer` seats, a host
  mode that binds the LAN interface, invite-code authentication/encryption,
  and per-seat state snapshots.

## Licensing

Bridge code is MIT (root `LICENSE`). XMage is MIT (`engine/LICENSE.txt`).
