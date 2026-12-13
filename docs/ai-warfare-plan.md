# AI Warfare, Country Relationships, Concurrent Defense & 300% Garrison Plan

> **Target branch:** `fix-authoritative-battles` (`web_game_server`)  
> **Status:** Draft plan — awaiting review/approval before implementation.

---

## Goals

1. **Aggressive enemy-country warfare:** AI alliance leaders (and optionally individual AI players) actively attack rival countries to eliminate all opposing countries, using an attack strength bar that scales with **country-to-country relationships**.
2. **Concurrent defense & regroup-to-retake:** AI alliance leaders organize defense immediately even while an offensive `ATTACK` order is active, using multiple concurrent alliance orders to either **immediately defend** an attacked city or **assemble nearby and retake** it.
3. **Reduced 300% neutral city guards:** Lower square (300%) neutral city garrisons to **1,000 soldiers × 10 normal armies** (200 per slot across 5 slots) + **2,000 soldiers × 1 elite command army** (400 per slot across 5 slots) = **12,000 total** (down from 15,000).

---

## 1. Country Relationships & Aggressive Enemy-Country Attacks

### 1.1 Country Relationship Persistence (`CountryRelationService` + Migration `V31`)

Add a deterministic, public-event-driven relationship model (never inspects private enemy economy or orders):

- **Table `country_relation` (in `V31__country_relations_and_square_garrisons.sql`):**
  ```sql
  CREATE TABLE country_relation (
      country_a  VARCHAR(32) NOT NULL REFERENCES country(id),
      country_b  VARCHAR(32) NOT NULL REFERENCES country(id),
      score      INT         NOT NULL DEFAULT 0 CHECK (score BETWEEN -100 AND 100),
      updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
      PRIMARY KEY (country_a, country_b),
      CHECK (country_a < country_b)
  );
  ```
- **Relationship tiers** (derived from effective score in `[-100, +100]`, starting at `0`):
  - `≤ -60`: **`WAR`** (交戰)
  - `-59 .. -20`: **`HOSTILE`** (敵對)
  - `-19 .. +19`: **`NEUTRAL`** (中立)
  - `≥ +20`: **`FRIENDLY`** (友好)
- **Automatic score updates from public war events** (`BattleSettlementService.finish()`):
  - Any finished country-vs-country battle: **`-15`** to `country_relation.score`.
  - City captured from another country: additional **`-25`** (total **`-40`** per conquest).
- **Dynamic strategic pressure (computed from public city counts in `WorldService`):**
  - Target country is the **dominant leader** (most cities and leading own country by ≥ 5 cities): **`-20`** effective relation (encourages alliances to gang up on the frontrunner).
  - Target country is **near elimination** (≤ 4 cities remaining): **`-15`** effective relation (encourages finishing off weakened countries).
- **Season reset:** Clear/reset `country_relation` in `SeasonService` alongside other season tables.
- **API exposure:** Include public `relations` array (`{countryA, countryB, score, stance}`) in `GET /api/world` so players and admins can inspect current diplomacy states.

### 1.2 Relationship-Driven, More Aggressive Attack Bar

Update `AllianceAiService.assess()` and `AllianceAiService.plan()`:

| Target Type | Effective Relation | Current Bar | Proposed New Bar (`contribution / defendingStrength`) |
| --- | --- | :---: | :---: |
| **Neutral city** | — | `1.30×` | **`1.10×`** |
| **Enemy country — `WAR`** | `≤ -60` | `1.60×` | **`1.05×`** |
| **Enemy country — `HOSTILE`** | `-59 .. -20` | `1.60×` | **`1.20×`** |
| **Enemy country — `NEUTRAL`** | `-19 .. +19` | `1.60×` | **`1.35×`** |
| **Enemy country — `FRIENDLY`** | `≥ +20` | `1.60×` | **`1.65×`** |

Additional willingness adjustments:
- **Incoming hostile margin:** Reduce from `× 1.25` → **`× 1.15`**.
- **Higher mobilization quota:** Raise per-bot army quota in `AllianceAiService.assess()` from:
  ```java
  ceil(own.size() * (0.25 + 0.10 * priority) * personality.cooperation)
  ```
  to:
  ```java
  ceil(own.size() * (0.35 + 0.12 * priority) * personality.cooperation)
  ```
  so Priority 4–5 war orders mobilize nearly all ready AI armies.
- **War motivation bonus:** Add **`+10`** to individual readiness score when evaluating `ATTACK` orders against a `WAR` or `HOSTILE` country so cautious personalities still participate in active wars.

### 1.3 AI Alliance Leaders & Solo AI Attacking Enemy Countries

- **`AllianceAiService.plan()`:**
  - Replace the neutral-only filter (`c.countryId() == null`) with all reachable non-friendly cities (`!g.countryId().equals(c.countryId()) && !c.battleActive()`).
  - Filter candidates using the relationship-based attack bar above (`available >= defendingStrength * bar`).
  - Rank eligible targets by:
    1. City multiplier (`300% > 150% > 100%`)
    2. War/hostility bonus (prioritize `WAR`/`HOSTILE` enemies, finishing off weak countries, and retaking recently lost cities)
    3. Strength advantage margin and shorter march time.
  - Issue **`ATTACK`** orders at **Priority 4** against enemy countries and **Priority 3** against neutral cities.
- **`AiPilotService.independentAction()`:**
  - Keep reinforcing adjacent threatened friendly cities as top priority.
  - Allow uncommitted solo AI armies to opportunistically `ATTACK` weakly defended or empty adjacent enemy-country cities when `effective >= defendingStrength * relationshipBar * personality.caution` (and no hostile reinforcements are visibly incoming).

---

## 2. Concurrent Defense & Regroup-to-Retake

`AllianceService` already allows up to **10 concurrent active orders**, and `AllianceAiService.tick()` already assigns unassigned armies in priority-descending order.

### 2.1 Separate Fast Reactive Defense from 30-Minute Offensive Planning

In `AllianceAiService.tick()`:
- **Reactive defense check (every 30 seconds per AI-led alliance, independent of `next_plan_at`):**
  - Runs **even when an `ATTACK` order is already `ACTIVE`**.
  - Never cancels an in-flight `ATTACK` order; instead issues a concurrent **Priority 5 `DEFEND` or `ASSEMBLE`** order so uncommitted idle armies defend first while committed attackers finish their push.
  - Deduplicates by city (never opens a second `DEFEND`/`ASSEMBLE` for a city already covered by an active defensive order) and bounds AI-created active orders (e.g., max 1 `ATTACK` + up to 2 `DEFEND`/`ASSEMBLE`).
- **Offensive planning clock (every 30 minutes, `next_plan_at`):**
  - Check whether the alliance has an active **`ATTACK`** order (rather than *any* active order), so an active `DEFEND`, `ASSEMBLE`, or `DONATE` order does not block offensive strategy.

### 2.2 Immediate `DEFEND` vs. `ASSEMBLE` & Retake

When a friendly city `C` has an active battle (`battleActive()`) or visible incoming hostile armies:

1. Find all idle uncommitted AI armies in the alliance with a safe friendly path to `C`.
2. Estimate whether reachable armies can arrive in time (before incoming hostiles arrive, or promptly during an active battle) and compare their combined strength to visible attackers.
3. Choose the defensive response:
   - **Branch A — Immediate `DEFEND` (Priority 5 on `C`):**
     - Used when nearby armies can arrive in time with meaningful strength (e.g., `≥ 0.65×` visible attackers, or a live battle on a 150%/300% city).
     - Armies march straight into `C` to hold it.
   - **Branch B — Group Up (`ASSEMBLE`, Priority 5 on adjacent staging city `S`) & Retake:**
     - Used when `C` cannot be reached in time or attackers are overwhelming.
     - Selects the safest adjacent friendly city `S` connected to `C` (not under attack itself) and issues `ASSEMBLE` on `S` so AI armies concentrate safely instead of trickling in piecemeal.
     - If `C` falls to the enemy (dropping relation toward `WAR`), the grouped force at `S` is immediately adjacent to `C` and will launch a Priority 4 `ATTACK` to retake `C` once it meets the `WAR` (`1.05×`) bar.

---

## 3. Reduce 300% Neutral City Guards

### Target Garrison Composition (300% Square Cities)

| Unit Group | Old Count | Old Per-Slot (5 slots) | New Count | New Per-Slot (5 slots) | Tier |
| --- | ---: | ---: | ---: | ---: | :---: |
| **10 × Normal armies** | 1,250 each (12,500) | 250 × 5 | **1,000 each (10,000)** | **200 × 5** | Tier 3 |
| **1 × Elite Command army** | 2,500 | 500 × 5 | **2,000** | **400 × 5** | Tier 4 |
| **Total** | **15,000** | — | **12,000** | — | — |

*(Impact: neutral 300% defender strength drops from ~471k to ~377k; combined with the new `1.10×` neutral attack bar, required AI coalition strength drops from ~612k to **~415k**.)*

### Code & Migration Changes

1. **`WorldGenerator.neutralSoldiers(double mult)`** (`src/main/java/com/fourbanners/server/world/WorldGenerator.java`):
   - Change `mult >= 3 ? 15000` → `mult >= 3 ? 12000`.
2. **`CityArmyService.generate(WorldService.CityDto city)`** (`src/main/java/com/fourbanners/server/world/CityArmyService.java`):
   - Change `int commandCount = tier == 3 ? 2500` → `tier == 3 ? 2000`.
   - Normal army formula `(city.neutralSoldiers() - commandCount) / 10` then yields `(12000 - 2000) / 10 = 1000`, and `CityArmy.distribute(...)` splits evenly into `[200, 200, 200, 200, 200]` for normal armies and `[400, 400, 400, 400, 400]` for the elite command army.
3. **Migration `V31__country_relations_and_square_garrisons.sql`:**
   - Update existing idle neutral 300% cities (`neutral_soldiers = 12000`) and delete their cached `city_garrison` rows so they regenerate cleanly on next visit without touching conquered cities or active battles:
     ```sql
     UPDATE city c SET neutral_soldiers = 12000
     WHERE country_id IS NULL
       AND multiplier >= 3
       AND NOT EXISTS (SELECT 1 FROM battle b WHERE b.city_id = c.id AND b.status = 'RUNNING');

     DELETE FROM city_garrison g USING city c
     WHERE g.city_id = c.id
       AND c.country_id IS NULL
       AND c.multiplier >= 3
       AND NOT EXISTS (SELECT 1 FROM battle b WHERE b.city_id = c.id AND b.status = 'RUNNING');
     ```

---

## 4. Verification & Test Plan

- **Update existing garrison assertions:**
  - `CityArmyApiTest.chosenCountryAndStableNeutralDeployment`: `{300, 12000, 3, 200, 400}`
  - `RestartPersistenceTest`: expected neutral counts `"2000,6000,12000,0,450"`
- **Add new integration tests in `AllianceTest` & `AiMultiActionTest`:**
  - Country relation decreases on battle and city capture, lowering the attack strength bar (`WAR` vs `NEUTRAL` vs `FRIENDLY`).
  - AI alliance leader initiates `ATTACK` against an enemy-country border city.
  - AI alliance leader issues concurrent `DEFEND` (immediate) or `ASSEMBLE` (when unreachable/outnumbered) while an `ATTACK` order is already `ACTIVE`.
  - Season reset clears `country_relation`.
- **Full suite verification:** Run `./mvnw -B -ntp verify` against disposable PostgreSQL and ensure all tests pass with zero failures.

---

## 5. Open Decisions to Confirm Before Implementation

1. **UI visibility for country relationships:** Keep server-only for now (with `/api/world` returning `relations`), or also add a Country Relations panel in `web_game_ui` (and optional admin editing)?
2. **Attack bar tuning:** Confirm whether `1.10×` (neutral) and `1.05× / 1.20× / 1.35× / 1.65×` (`WAR` / `HOSTILE` / `NEUTRAL` / `FRIENDLY`) feel right, or if you want them more/less aggressive.
3. **Solo AI attacks on enemy countries:** Enable opportunistic solo AI attacks on weak/empty adjacent enemy cities as well, or restrict enemy-country attacks to alliance-coordinated orders only?
