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

Copy `src/main/resources/balance-default.json` to ignored `balance.local.json` to tune prototype values. Restart to load it. Elapsed production is settled using the previously persisted balance before switching to new rates. This is **not** the final live configuration system. Production is private and lazily accrued; money is player-wide, while wood, iron, food, and warehouse caps are per land.

## Verify against PostgreSQL

Create a **disposable separate** database named `four_banners_test`, owned by your test role. Set `TEST_DB_PASSWORD` in the environment, then:

```sh
./mvnw -B -ntp verify
```

On Windows use `.\mvnw.cmd -B -ntp verify`. Optional overrides are `TEST_DB_URL` and `TEST_DB_USERNAME` (defaults: local `four_banners_test` and `game`). Each context creates its own random schema and removes only that schema afterward. Tests fail, rather than silently skip, if PostgreSQL is unavailable. They cover authentication/CSRF, privacy, map distribution/connectivity, offline production, spending and concurrency, transfers, recruitment, training, and restart persistence/balance changes.

`GET /api/health` is a liveness endpoint, not a database health or capacity guarantee. HTTP contracts and alpha defaults are in the UI repository's `docs/api-contract.md`.

## Scope and security

Implemented: registration/login/logout, public world/catalogue, private economy, 4×4 building upgrades, supplies, recruitment/cooldowns, reserve training, and persistent sessions. Spring Security protects mutations with CSRF tokens and hashes passwords with PBKDF2. Public authentication has bounded in-memory rate limiting; do not regard that as complete abuse protection.

**Still pending:** armies, travel, battles, groups, game-controlled AI, conquest, progression, season results, live balance publication, password recovery, and production operations/load testing. Start with trusted testers and unique test passwords. Do not expose PostgreSQL, commit credentials, or deploy this as a finished public war game.
