# web_game_server

Authoritative **Four Banners economy alpha** backend: Java 25, Spring Boot 3.5, Maven, PostgreSQL 15+, Flyway, and database-backed sessions. The companion [web_game_ui](https://github.com/tmman-ops/web_game_ui) repository owns the browser UI and shared design documents.

## Start on Windows

Follow the UI repository's [Windows hosting guide](https://github.com/tmman-ops/web_game_ui/blob/main/docs/windows-hosting.md) (also available in your UI checkout at `docs/windows-hosting.md`). It covers prerequisites, database creation, and backups. Clone the repos as siblings at `D:\web_game_ui` and `D:\web_game_server`, then:

```powershell
Set-Location D:\web_game_server
powershell -NoProfile -ExecutionPolicy Bypass -File .\scripts\build-game.ps1
powershell -NoProfile -ExecutionPolicy Bypass -File .\scripts\start-game.ps1 -Public
```

The server prompts for the database password without echoing it. In a second window, run `scripts\start-tunnel.ps1` the same way. Share the HTTPS `trycloudflare.com` address it prints; no paid domain, Docker, or router port forwarding is needed. Keep the server, PostgreSQL, and tunnel running. For local-only testing, omit `-Public` and visit port 8080 on your own computer.

## Build and run directly

Use JDK 25. `mvnw`/`mvnw.cmd` downloads Maven automatically. Create a PostgreSQL database named `four_banners` owned by a login role named `game`, and set `DB_PASSWORD` privately in the server process environment.

```sh
./mvnw -B -ntp -DskipTests package
# Set GAME_UI_PATH to the absolute path of the UI checkout's built dist directory.
java -jar target/web-game-server.jar
```

Flyway applies versioned schema migrations on startup. The world is seeded once and survives restarts. Never use your live database for tests or run multiple game-server instances against it in this milestone.

| Variable | Default / purpose |
| --- | --- |
| `DB_URL` | `jdbc:postgresql://127.0.0.1:5432/four_banners` |
| `DB_USERNAME` | `game` |
| `DB_PASSWORD` | Required; no committed password |
| `GAME_UI_PATH` | Absolute UI `dist` path; unset means API-only |
| `GAME_BIND_ADDRESS`, `GAME_PORT` | `127.0.0.1`, `8080` |
| `GAME_SECURE_COOKIES` | `false` locally; set `true` behind public HTTPS |
| `GAME_BALANCE_PATH` | Optional JSON balance file; defaults to bundled `balance-default.json` |
| `GAME_WORLD_SEED` | Optional seed for initial world generation only |

Use the in-game **Administration** page to publish validated numeric balance changes without restarting. Promote an existing account explicitly in `four_banners`: `UPDATE game_user SET is_admin = TRUE WHERE lower(username) = lower('your_game_username');`, then reload/sign in again. No account is an admin by default. Publication is revision-checked, audited, and settles elapsed production at old rates before switching. Existing paid jobs and marches keep their deadlines. Money is player-wide; wood, iron, food, and caps are per land.

### Explicitly initialized AI pilot

The server contains a bounded deterministic pilot for twenty independently persisted bots. It never creates accounts at startup and has no inference provider or paid-model integration. An authenticated admin must explicitly `POST /api/admin/ai/initialize` once. The idempotent operation creates `FourBannersAI01` through `FourBannersAI20`, or adds the missing ten to an existing ten-bot pilot without changing existing state/deadlines. New decisions are staggered by three minutes. A scheduler checks due decisions every 60 seconds; set `game.ai.scheduler-enabled=false` to disable it and alliance automation.

An admin can explicitly `POST /api/admin/ai/run-due` with `{ "execute": false }` to persist due JSON snapshots and deterministic plans without gameplay mutation. `{ "execute": true }` executes an ordered plan of at most ten actions through the same economy and army validations used by players. Supported actions are `RECRUIT`, `BUILD`, `TRAIN`, `ESTABLISH_LAND`, `FORM`, `MARCH`, and `ATTACK` (the conservative planner does not currently generate hostile attacks). The planner recruits when appropriate, queues independently affordable buildings/upgrades, and trains only when the snapshot already has the required completed barracks; queued jobs keep their normal completion times. It never treats a building queued earlier in the same plan as completed.

Each action and its durable `SUCCEEDED` outcome commit atomically. Actions run in order. The first validation rejection is recorded as `FAILED`, already committed actions remain, and later actions become `SKIPPED`; the decision is `PARTIAL` or `FAILED`. Reserving the unique bot/due-time decision before execution prevents a repeated due call from replaying spending. `run-due` resumes any durable `RUNNING` decision from its first persisted `PENDING` outcome before reserving another plan, and row locking serializes concurrent executors. A dry run stores all outcomes as `PENDING`. Existing V4 single-action JSON remains unchanged and readable. Example stored plan:

```json
{
  "reason": "Execute independent economy actions in order.",
  "actions": [
    {"kind": "RECRUIT", "reason": "Recruit the first leader.", "arguments": {"cityId": "c001"}},
    {"kind": "BUILD", "reason": "Queue an affordable INFANTRY_BARRACKS on an empty slot.",
     "arguments": {"landId": "…", "slot": 1, "type": "INFANTRY_BARRACKS"}}
  ],
  "outcomes": [
    {"index": 0, "status": "SUCCEEDED", "code": null, "message": null},
    {"index": 1, "status": "SUCCEEDED", "code": null, "message": null}
  ]
}
```

Snapshots project due production and jobs without saving them, and contain that bot's private economy, reserve troops, leaders and persisted formed armies plus the public world and current public army movement metadata; they never query another player's private state or settle army arrivals. Decision deadlines, snapshots, plans, and outcomes are durable in PostgreSQL. Each plan prioritizes random friendly deployment toward half the formed armies (rounded up, including armies already travelling), subject to safe adjacent routes and the ten-action limit. Formations use available reserve type/tier/count and near-even five-slot distribution, retaining enough carried food for five attacks. New neutral formations also use five slots; existing saved formations are unchanged. The separate alliance planner assesses public targets and issues advisory assemble/attack/defend orders. There is no LLM planner. Admin army reassignment is rejected rather than changing only the displayed owner while leaving command rights and leader ownership inconsistent.

Paid gameplay inference remains unsupported and disabled. Do not add a provider or scheduled runner until there is a transactionally enforced shared daily ledger capped at $1 across all ten bots, price reservation before each call, idempotent call keys, durable reconciliation, and sleep-until-reset behavior when the remaining balance cannot admit a call.

An optional `GAME_BALANCE_PATH` file remains a startup override. Only a changed file replaces persisted admin settings. Start from the current `src/main/resources/balance-default.json`, including its `rules` object; older custom files must be updated. Defaults include 2× production, level-10 producer buildings, 60 seconds × destination building level, 1 second per trained soldier, and paid timed transfers.

## Verify against PostgreSQL

Create a **disposable separate** database named `four_banners_test`, owned by your test role. Set `TEST_DB_PASSWORD` in the environment, then:

```sh
./mvnw -B -ntp verify
```

On Windows use `.\mvnw.cmd -B -ntp verify`. Optional overrides are `TEST_DB_URL` and `TEST_DB_USERNAME` (defaults: local `four_banners_test` and `game`). Each context creates its own random schema and removes only that schema afterward. Tests fail, rather than silently skip, if PostgreSQL is unavailable. They cover authentication/CSRF, privacy, map distribution/connectivity, offline production, spending and concurrency, transfers, recruitment, training, and restart persistence/balance changes.

`GET /api/health` is a liveness endpoint, not a database health or capacity guarantee. HTTP contracts and alpha defaults are in the UI repository's `docs/api-contract.md`.

## Scope and security

Implemented: registration with country choice, login/logout, public world/catalogue, private economy, concurrent timed 4×4 building upgrades, paid timed supplies, recruitment/cooldowns, queued training, live admin balance publication, persisted army formations/positions, friendly travel, and persistent sessions. Spring Security protects mutations with CSRF tokens and hashes passwords with PBKDF2. Public authentication has bounded in-memory rate limiting; do not regard that as complete abuse protection.

**Still pending:** metered AI inference, password recovery, and production operations/load testing. Start with trusted testers and unique test passwords. Do not expose PostgreSQL, commit credentials, or deploy this as a finished public war game.

## Shared battle engine and durable live battles

`BattleEngine` is the single runtime rules engine. It resolves movement and five ordered slot attacks using the attacking soldiers and tier, consumes food, admits reinforcements at round boundaries, and awards the defender victory at the round limit. The existing 20×20 battlefield size is retained.

`BattleService` owns real arrivals, two-country admission and persisted playback checkpoints. `BattleSettlementService` applies survivors, food, city ownership, captured-land destruction, player/leader kill credit and reports in the final checkpoint transaction. It locks only participating players and owners losing land, in user-ID order. A failure rolls back that battle's checkpoint, not other battles; retries cannot duplicate rewards or reports. Army commands share its short transaction lock. The scheduler resumes saved checkpoints after restart; no browser must stay connected. `GET /api/cities/{id}/battle` returns `{battle: snapshot-or-null}` and `/battle/stream` sends complete snapshots. Closing a viewer only closes the viewer.

`POST /api/simulation/create` takes `{armies, settings}`; `/api/simulation/step` takes the returned state and returns `{state, frames}`. These stateless, CSRF-protected endpoints require no account, never load game records and never write simulation results. The simulator UI needs the Java backend and supports up to 100 test armies. Live battles have no simulator army-count cap. Existing damage defaults remain provisional balance choices, not a new balancing pass.

Migration V8 adds checkpoints and a unique running-battle-per-city index. Legacy RUNNING records without checkpoints become INTERRUPTED without changing their armies; subsequent scheduling uses their persisted troops. Back up and restore-test before deployment. A database that used version 7 for a different migration (such as `five_slot_armies`) must have its migration history reconciled explicitly first; do not reset the database or blindly run Flyway repair.

## Progression, reports and independent workers

- Level 1 starts at zero kills. Additional kills per level double: leaders need 100, 200, 400…; players need 2,500, 5,000, 10,000…. Thus cumulative level-4 thresholds are 700 and 17,500. Neutral kills count. A player's credit is the sum of their participating armies' kills; each leader receives only its own armies' kills, including armies destroyed in the battle.
- Leader attack, speed and leadership gain their individual growth values. Fractional growth accumulates across levels before conversion to integer ability points. Future battle admissions snapshot the updated abilities; an active battle's stats do not change mid-turn.
- Daily money defaults to 500 at level 1, +100 per level. Admin `dailyMoneyByLevel` entries override explicit levels; beyond the list the final nonnegative difference continues (a one-entry list uses +100). Offline UTC days settle using the old level before a promotion; there is no retroactive reward increase. Money is credited lazily on the next settlement, once per UTC day.
- V11 adds immutable `battle_report` rows keyed by `(battle_id,user_id)`. Every admitted human or bot participant receives a private report, including zero-kill and defeated participants. Never-admitted pending armies and spectators do not. Reports include country totals, personal armies/losses/kills/food use and before/after levels. `GET /api/reports?before=<battle-id>` returns up to 50 reports in descending battle-ID order; `POST /api/reports/{id}/read` marks only the authenticated player's report read. Existing completed battles are not backfilled; existing player kill totals remain, but historical leader credit was not recorded and starts at zero.
- `GameWorkers` gives battle, economy-AI and alliance-AI separate scheduling threads. Individual economy plans execute on four AI worker threads, sequentially within each player's plan. Transactions use a five-second statement deadline and a 500ms database lock wait; lock conflicts leave durable pending actions for retry. These are thread and transaction boundaries, not protection from a shared database outage or CPU exhaustion.
- The AI population can grow idempotently from ten to twenty through the admin initialization endpoint. Alliance leaders may be bots; advisory assemble/attack/defend orders can receive partial contributions or refusals. Deployment readiness requires at least 500 soldiers and food for three attacks. AI decisions use public map/movement information and their own private state, with no paid inference calls.

The UI has a private Battle reports inbox, leader progression/ability details, full-attack-round food estimates and city Deployment / My land sections. Food estimates use the battlefield's `foodPerSoldier`, current soldier count and carried food; casualties or partial slot attacks can change actual endurance. The obsolete TypeScript battle reducer was removed; simulator form/presentation helpers remain, while both live and simulated battles execute Java rules.

## Alliance AI decisions

AI commanders review strategy every 30 minutes. Waiting for armies or retaining an active objective counts as a decision and advances the persisted deadline; restarting does not reset it or replay missed decisions. The last review time and reason are stored on the alliance. The independent alliance scheduler still ticks every two seconds to execute agreed departures and monitor completed or invalid objectives; AI members reassess readiness every 30 seconds while an order is active. These checks do not issue new commander orders.

AI players separately review alliance membership every 30 minutes. A country has a soft target of one alliance per six players, rounded up, including humans and AI. Expansion, infantry, cavalry and tactical personalities can found a new alliance when that target is unmet. Other personalities can also found one if no alliance admits them. Existing members only leave AI-led alliances with at least four members and no active order; leaders and members of human-led alliances stay. Human players are never automatically moved.

Joining weighs group size, kill-based success and stable individual affinity. Builders, merchants and expansionists prefer smaller groups; other personalities favor established groups, adjusted by cooperation and caution. Existing members need a score improvement of at least 15 to switch unless their group is over capacity. Country boundaries, minimum levels, invitations and membership caps remain enforced. Migration V21 staggers existing players' first membership reviews across 30 minutes and stores the next deadline and latest reason on each AI player.

Alliances start at level 1 with six places and gain two places per level, capped at level 28 with 60 members: capacity = min(60, 6 + 2 × (level − 1)). Each next level costs 1,000 × (current level × 2) additional alliance kills: 2,000, 4,000, 6,000…; cumulative thresholds are 2,000 for level 2, 6,000 for level 3, and 756,000 for level 28. Levels are calculated from existing kill totals. Existing oversized alliances retain members but cannot recruit. Leaders can set minimum player level (1–50), choose invitation-only recruitment, invite a same-country unaffiliated player, and remove members. Invitations require acceptance and do not reserve capacity or waive the level requirement. Removed members need a new invitation to rejoin that alliance, even after joining another group. Kicked AI review membership on the next scheduler tick, choosing another eligible alliance or founding one if none admit them. Removal cancels alliance assignments, not travel already underway.

On their 30-minute review, tactical AI leaders use invitation-only recruitment and minimum level up to three; military specialists use open recruitment with minimum level up to two. The minimum never exceeds the leader's own player level. Guardians use invitations at level one; other personalities welcome level-one players. Invitation-only AI leaders invite eligible unaffiliated bots, whose next membership review independently chooses whether to join. AI policy changes do not automatically expel members.

Alliances support ten concurrent orders, each independently cancellable. Defence and assembly remain active until their expiry (default one hour after arrival; maximum seven days), allowing later reinforcement. Attacks retain coordinated arrival and normally expire 30 seconds afterwards. Higher priority orders allocate unassigned armies first; a committed army cannot be assigned to another active order. Expiry releases commitments without recalling travel or stopping combat.

Enemy peacetime city battlefield responses redact slots, food and leader combat attributes at the API boundary, showing `?` instead of a troop count. Friendly cities and neutral garrisons remain visible. Live combat remains public, with a round-statistics button showing committed and remaining soldiers plus current-round kills and losses. Army count badges include a small country-coloured flag.

## Administration and season restart

Admin player edits cover username, money, kill total, land reserves and owned leaders. Edits require the loaded version and are audited. Active-battle players cannot be edited; deployed leaders cannot be removed or reduced below their army's capacity. Levels derive from kills; edited ability values are the leader's current abilities.

The persistent 150-entry hero catalog controls future S/A/B recruits, including fixed abilities and growth. Rarity probabilities still come from balance settings. Duplicates are allowed; C–E recruits remain generated. Editing a template does not rewrite existing recruits. Existing S leaders receive historical names without losing abilities or IDs.

Players can dismiss undeployed leaders and abandon lands without reserves, pending jobs or transfers, outside battle. Buildings and resources on abandoned land are lost. AI can replace unused low-tier leaders at capacity and empty lower-production land when an affordable higher-production friendly city exists. Own stationary armies in the same peaceful friendly city can transfer food directly, without needing a land there.

Admin next-season settings choose circle/triangle/square counts, minimum map spacing and duration. Counts are multiples of four to keep regions balanced; starting cities connect only to circles. Spacing changes layout, while travel time remains configured per road and troop type in balance settings.

`POST /api/admin/season/restart` requires the ended season's ID as `confirmation` and refuses active battles. It archives final rankings and reports, preserves accounts/admin access and hero templates, and clears economy, armies, alliances and progression in one transaction. Humans choose a new country through `/api/season/join`; bots restart in their previous country. Battle IDs are never reused; the report inbox includes archived reports. `/api/seasons` exposes archived rankings.

Season restart uses a single-server maintenance barrier: HTTP requests and AI/battle scheduler passes finish before reset; normal workers otherwise remain concurrent. Run only one game server against a season database when using reset. Multi-instance maintenance coordination and a frozen post-season phase are not implemented; gameplay continues after the end timestamp until the admin restarts it. Back up before using this destructive admin operation.
