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

An optional `GAME_BALANCE_PATH` file remains a startup override. Only a changed file replaces persisted admin settings. Start from the current `src/main/resources/balance-default.json`, including its `rules` object; older custom files must be updated. Defaults include 2× production, level-10 producer buildings, 60 seconds × destination building level, 2 seconds per trained soldier, and paid timed transfers.

## Verify against PostgreSQL

Create a **disposable separate** database named `four_banners_test`, owned by your test role. Set `TEST_DB_PASSWORD` in the environment, then:

```sh
./mvnw -B -ntp verify
```

On Windows use `.\mvnw.cmd -B -ntp verify`. Optional overrides are `TEST_DB_URL` and `TEST_DB_USERNAME` (defaults: local `four_banners_test` and `game`). Each context creates its own random schema and removes only that schema afterward. Tests fail, rather than silently skip, if PostgreSQL is unavailable. They cover authentication/CSRF, privacy, map distribution/connectivity, offline production, spending and concurrency, transfers, recruitment, training, and restart persistence/balance changes.

`GET /api/health` is a liveness endpoint, not a database health or capacity guarantee. HTTP contracts and alpha defaults are in the UI repository's `docs/api-contract.md`.

## Scope and security

Implemented: registration with country choice, login/logout, public world/catalogue, private economy, concurrent timed 4×4 building upgrades, paid timed supplies, recruitment/cooldowns, queued training, live admin balance publication, persisted army formations/positions, friendly travel, and persistent sessions. Spring Security protects mutations with CSRF tokens and hashes passwords with PBKDF2. Public authentication has bounded in-memory rate limiting; do not regard that as complete abuse protection.

**Still pending:** authoritative live battles, hostile travel/conquest, groups, game-controlled AI, progression, season results, password recovery, and production operations/load testing. The UI's combat sandbox is browser-only and never mutates real troops or awards kills. See the UI's `docs/data-and-flows.md` for actual schema and sequence diagrams. Start with trusted testers and unique test passwords. Do not expose PostgreSQL, commit credentials, or deploy this as a finished public war game.
