package com.fourbanners.server.battle;

import java.util.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fourbanners.server.api.ApiException;
import com.fourbanners.server.world.CityArmy;

/** One deterministic rules engine for durable live battles and isolated simulations. No I/O. */
public final class BattleEngine {
    private static final ObjectMapper COPY = new ObjectMapper().findAndRegisterModules();
    public static final int SIZE = 20;

    public static class Settings {
        public String defenderCountryId;
        public int cityDefenseLevel;
        public double[] tierAttack = {4, 6, 9, 13};
        public double[] tierHp = {40, 56, 76, 100};
        public double foodPerSoldier = .01, counterBonus = .5, attackBaseline = 50;
        public int maxRounds = 100;
        public Map<String, Integer> movement = Map.of("INFANTRY", 3, "CAVALRY", 6, "ARCHER", 3);
        public Map<String, Integer> range = Map.of("INFANTRY", 1, "CAVALRY", 1, "ARCHER", 2);
    }
    public record Outcome(String winner, String reason, int round) { }
    public record Cell(int x, int y) { }
    public record Frame(Map<String, Object> event, List<CityArmy> armies) { }
    public record Step(State state, List<Frame> frames) { }
    public record CountryRound(String countryId, long committed, long survivors, long roundLosses, long roundKills) { }
    public record RoundResult(int round, List<CountryRound> countries) { }
    public static class State {
        public Settings settings;
        public int round;
        public List<CityArmy> armies = new ArrayList<>(), pending = new ArrayList<>();
        public List<String> turnQueue = new ArrayList<>();
        public Outcome outcome;
        public List<Map<String, Object>> log = new ArrayList<>();
        public long nextSeq = 1;
        public List<CityArmy> roundStart = new ArrayList<>();
        public List<RoundResult> completedRounds = new ArrayList<>();
    }

    public static State create(List<CityArmy> armies, Settings settings) {
        if (armies == null || settings == null) invalid();
        State s = new State(); s.settings = copy(settings, Settings.class);
        s.armies = new ArrayList<>(armies.stream().map(a -> copy(a, CityArmy.class)).toList());
        validate(s);
        s.armies.forEach(a -> a.side = side(a, s));
        s.armies.removeIf(a -> total(a) == 0);
        return s;
    }

    /** Simulation input is untrusted, but never references real army/player records. */
    public static void validate(State s) {
        if (s == null || s.settings == null || s.armies == null || s.pending == null
                || s.turnQueue == null || s.log == null || s.nextSeq < 1
                || s.round < 0 || s.round > 100) invalid();
        Settings c = s.settings;
        if (c.defenderCountryId == null || c.defenderCountryId.isBlank() || c.maxRounds < 1 || c.maxRounds > 100
                || c.cityDefenseLevel < 0 || c.cityDefenseLevel > 3
                || !bounded(c.attackBaseline, .01, 10000) || !bounded(c.counterBonus, 0, 10)
                || !bounded(c.foodPerSoldier, 0, 1000) || c.tierAttack == null || c.tierHp == null
                || c.tierAttack.length != 4 || c.tierHp.length != 4 || c.movement == null || c.range == null) invalid();
        for (int i = 0; i < 4; i++) if (!bounded(c.tierAttack[i], 0, 10000) || !bounded(c.tierHp[i], .01, 10000)) invalid();
        for (String type : List.of("INFANTRY", "CAVALRY", "ARCHER")) {
            if (c.movement.get(type) == null || c.range.get(type) == null || c.movement.get(type) < 0
                    || c.movement.get(type) > 20 || c.range.get(type) < 1 || c.range.get(type) > 20) invalid();
        }
        Set<String> ids = new HashSet<>(), countries = new HashSet<>();
        countries.add(c.defenderCountryId);
        for (CityArmy a : concat(s.armies, s.pending)) {
            if (a == null || a.id == null || !ids.add(a.id) || a.countryId == null || a.type == null
                    || !c.movement.containsKey(a.type) || a.x < 0 || a.y < 0 || a.x >= SIZE || a.y >= SIZE
                    || a.attack < 0 || a.attack > 10000 || a.speed < 0 || a.speed > 10000
                    || !bounded(a.food, 0, 1_000_000_000) || a.slots == null || a.slots.size() > 5) invalid();
            for (var slot : a.slots) if (slot == null || slot.tier() < 1 || slot.tier() > 4
                    || slot.count() < 0 || slot.count() > 100_000) invalid();
            countries.add(a.countryId);
        }
        if (countries.size() > 2) throw ApiException.badRequest("TWO_COUNTRIES_ONLY", "Only the defending and one attacking country may fight.");
    }
    private static boolean bounded(double n, double min, double max) { return Double.isFinite(n) && n >= min && n <= max; }
    private static void invalid() { throw ApiException.badRequest("INVALID_BATTLE", "Invalid battle state or settings."); }
    private static List<CityArmy> concat(List<CityArmy> a, List<CityArmy> b) {
        List<CityArmy> result = new ArrayList<>(a); result.addAll(b); return result;
    }
    public static <T> T copy(T value, Class<T> type) { return COPY.convertValue(value, type); }
    private static String side(CityArmy a, State s) { return a.countryId.equals(s.settings.defenderCountryId) ? "DEFENDER" : "ATTACKER"; }
    public static long total(CityArmy a) { return a.slots.stream().mapToLong(CityArmy.Slot::count).sum(); }

    /** Advance exactly one leader turn; frames capture each slot separately for both viewers. */
    public static Step step(State input) {
        State s = copy(input, State.class);
        s.armies.removeIf(a -> total(a) == 0);
        s.pending.removeIf(a -> total(a) == 0);
        s.turnQueue.removeIf(id -> s.armies.stream().noneMatch(a -> a.id.equals(id)));
        List<Frame> frames = new ArrayList<>();
        if (s.outcome != null) return new Step(s, frames);
        if (s.turnQueue.isEmpty()) {
            s.round++;
            emit(s, frames, "ROUND_START");
            List<String> admitted = new ArrayList<>();
            for (var it = s.pending.iterator(); it.hasNext();) {
                CityArmy a = it.next(); a.side = side(a, s);
                if (s.armies.stream().anyMatch(o -> !o.countryId.equals(a.countryId) && o.x == a.x && o.y == a.y)) {
                    emit(s, frames, "REINFORCEMENT_DELAYED", "armyId", a.id); continue;
                }
                s.armies.add(a); admitted.add(a.id); it.remove();
            }
            if (!admitted.isEmpty()) emit(s, frames, "REINFORCEMENTS", "armyIds", admitted);
            s.roundStart = new ArrayList<>(s.armies.stream().map(a -> copy(a, CityArmy.class)).toList());
            if (finishElimination(s, frames)) return new Step(s, frames);
            s.turnQueue = new ArrayList<>(s.armies.stream().sorted(Comparator.comparingInt((CityArmy a) -> -a.speed)
                    .thenComparing(a -> a.id)).map(a -> a.id).toList());
        }
        CityArmy actor = null;
        while (actor == null && !s.turnQueue.isEmpty()) {
            String id = s.turnQueue.removeFirst();
            actor = s.armies.stream().filter(a -> a.id.equals(id)).findFirst().orElse(null);
        }
        if (actor != null) turn(s, frames, actor);
        s.turnQueue.removeIf(id -> s.armies.stream().noneMatch(a -> a.id.equals(id)));
        if (s.outcome == null && s.turnQueue.isEmpty() && s.round >= s.settings.maxRounds)
            finish(s, frames, "DEFENDER", "ROUND_LIMIT");
        if (s.outcome != null || s.turnQueue.isEmpty()) {
            var rows = new ArrayList<CountryRound>();
            for (String country : s.roundStart.stream().map(a -> a.countryId).distinct().toList()) {
                long start = s.roundStart.stream().filter(a -> a.countryId.equals(country)).mapToLong(BattleEngine::total).sum();
                long survivors = s.armies.stream().filter(a -> a.countryId.equals(country)).mapToLong(BattleEngine::total).sum();
                // Battles have two sides and no friendly fire. This also works when the simulator omits its log.
                long kills = s.roundStart.stream().filter(a -> !a.countryId.equals(country)).mapToLong(BattleEngine::total).sum()
                        - s.armies.stream().filter(a -> !a.countryId.equals(country)).mapToLong(BattleEngine::total).sum();
                rows.add(new CountryRound(country, start, survivors, start-survivors, kills));
            }
            if (!rows.isEmpty()) s.completedRounds.add(new RoundResult(s.round, rows));
        }
        return new Step(s, frames);
    }

    private static void turn(State s, List<Frame> frames, CityArmy a) {
        emit(s, frames, "TURN_START", "armyId", a.id);
        if (!a.foodDepleted && a.slots.stream().noneMatch(slot -> slot.count() > 0 && slot.count() * s.settings.foodPerSoldier <= a.food + 1e-9)) {
            a.foodDepleted = true; emit(s, frames, "FOOD_DEPLETED", "armyId", a.id);
        }
        if (a.foodDepleted) {
            emit(s, frames, "NO_FOOD_FOCUS", "armyId", a.id);
            move(s, frames, a, path(s, a, null)); return;
        }
        CityArmy target = nearest(s, a, Integer.MAX_VALUE);
        int range = s.settings.range.get(a.type);
        if (target != null && distance(a.x, a.y, target.x, target.y) > range) move(s, frames, a, path(s, a, target));
        for (int i = 0; i < a.slots.size(); i++) {
            var slot = a.slots.get(i);
            if (slot.count() == 0) continue;
            CityArmy enemy = nearest(s, a, range);
            if (enemy == null) { if (i == 0) emit(s, frames, "NO_TARGET", "armyId", a.id); break; }
            double food = slot.count() * s.settings.foodPerSoldier;
            if (food > a.food + 1e-9) {
                emit(s, frames, "SLOT_NO_FOOD", "armyId", a.id, "slotIndex", i, "tier", slot.tier(),
                        "soldiers", slot.count(), "foodNeeded", food, "foodLeft", a.food); continue;
            }
            a.food = Math.max(0, a.food - food);
            int targetSlot = 0;
            while (enemy.slots.get(targetSlot).count() == 0) targetSlot++;
            var front = enemy.slots.get(targetSlot);
            boolean counter = Map.of("INFANTRY", "ARCHER", "ARCHER", "CAVALRY", "CAVALRY", "INFANTRY").get(a.type).equals(enemy.type);
            double damage = slot.count() * s.settings.tierAttack[slot.tier() - 1] * a.attack / s.settings.attackBaseline
                    * (counter ? 1 + s.settings.counterBonus : 1);
            int level=s.settings.cityDefenseLevel;
            if(a.countryId.equals(s.settings.defenderCountryId))damage*=1+level*.05;
            if(enemy.countryId.equals(s.settings.defenderCountryId))damage/=1+(level==3?.20:level*.05);
            long kills = Math.min(front.count(), (long) Math.floor(damage / s.settings.tierHp[front.tier() - 1] + 1e-9));
            enemy.slots.set(targetSlot, new CityArmy.Slot(front.tier(), front.count() - kills));
            emit(s, frames, "ATTACK", "armyId", a.id, "troopType", a.type, "slotIndex", i, "tier", slot.tier(),
                    "soldiers", slot.count(), "targetId", enemy.id, "targetType", enemy.type, "targetTier", front.tier(), "targetSlotIndex", targetSlot,
                    "from", new Cell(a.x, a.y), "to", new Cell(enemy.x, enemy.y), "distance", distance(a.x,a.y,enemy.x,enemy.y),
                    "counter", counter, "damage", damage, "kills", kills, "foodSpent", food);
            if (front.count() == kills) {
                emit(s, frames, "SLOT_DESTROYED", "armyId", enemy.id, "tier", front.tier(), "slotIndex", targetSlot);
            }
            if (total(enemy) == 0) {
                s.armies.remove(enemy); emit(s, frames, "ARMY_DESTROYED", "armyId", enemy.id);
                if (finishElimination(s, frames)) return;
            }
        }
    }
    private static CityArmy nearest(State s, CityArmy a, int range) {
        return s.armies.stream().filter(o -> !o.countryId.equals(a.countryId) && total(o) > 0
                && distance(a.x,a.y,o.x,o.y) <= range).min(Comparator.comparingInt((CityArmy o) -> distance(a.x,a.y,o.x,o.y))
                .thenComparing(o -> o.id)).orElse(null);
    }
    private static int distance(int x, int y, int tx, int ty) { return Math.abs(x-tx) + Math.abs(y-ty); }

    /** BFS avoids enemy cells; stable ties use fewest steps, then y/x. Null target means nearest edge. */
    private static List<Cell> path(State s, CityArmy a, CityArmy target) {
        Set<Integer> blocked = new HashSet<>();
        for (CityArmy o : s.armies) if (!o.countryId.equals(a.countryId)) blocked.add(o.y * SIZE + o.x);
        int[] steps = new int[SIZE*SIZE], parent = new int[SIZE*SIZE];
        Arrays.fill(steps, -1); Arrays.fill(parent, -1);
        int start = a.y * SIZE + a.x; steps[start] = 0;
        ArrayDeque<Integer> queue = new ArrayDeque<>(); queue.add(start);
        int limit = target == null ? SIZE*SIZE : s.settings.movement.get(a.type);
        while (!queue.isEmpty()) {
            int k = queue.remove(); if (steps[k] >= limit) continue;
            for (int[] d : new int[][]{{0,-1},{-1,0},{1,0},{0,1}}) {
                int x = k % SIZE + d[0], y = k / SIZE + d[1], n = y * SIZE + x;
                if (x < 0 || y < 0 || x >= SIZE || y >= SIZE || steps[n] >= 0 || blocked.contains(n)) continue;
                steps[n] = steps[k]+1; parent[n] = k; queue.add(n);
            }
        }
        int best = start; long score = Long.MAX_VALUE;
        for (int k = 0; k < steps.length; k++) if (steps[k] >= 0) {
            int x = k % SIZE, y = k / SIZE;
            long candidate;
            if (target == null) {
                if (x != 0 && y != 0 && x != SIZE-1 && y != SIZE-1) continue;
                candidate = steps[k] * 1000L + k;
            } else {
                int distance = distance(x,y,target.x,target.y);
                candidate = (distance <= s.settings.range.get(a.type) ? 0 : 100_000_000L + distance * 1_000_000L) + steps[k]*1000L+k;
            }
            if (candidate < score) { score = candidate; best = k; }
        }
        LinkedList<Cell> result = new LinkedList<>();
        for (int k = best; k != -1; k = parent[k]) result.addFirst(new Cell(k % SIZE, k / SIZE));
        return result.subList(0, Math.min(result.size(), s.settings.movement.get(a.type)+1));
    }
    private static void move(State s, List<Frame> frames, CityArmy a, List<Cell> path) {
        if (path.size() < 2) return;
        a.x = path.getLast().x(); a.y = path.getLast().y();
        emit(s, frames, "MOVE", "armyId", a.id, "path", path);
    }
    private static boolean finishElimination(State s, List<Frame> frames) {
        boolean defender = s.armies.stream().anyMatch(a -> side(a,s).equals("DEFENDER") && total(a)>0);
        boolean attacker = s.armies.stream().anyMatch(a -> side(a,s).equals("ATTACKER") && total(a)>0);
        if (defender && attacker) return false;
        finish(s, frames, attacker ? "ATTACKER" : "DEFENDER", "ELIMINATION"); return true;
    }
    private static void finish(State s, List<Frame> frames, String winner, String reason) {
        s.outcome = new Outcome(winner, reason, s.round); s.turnQueue.clear();
        emit(s, frames, "BATTLE_END", "outcome", s.outcome);
    }
    private static void emit(State s, List<Frame> frames, String kind, Object... values) {
        Map<String,Object> event = new LinkedHashMap<>(); event.put("kind",kind); event.put("seq",s.nextSeq++); event.put("round",s.round);
        for (int i=0;i<values.length;i+=2) event.put((String)values[i],values[i+1]);
        s.log.add(event); frames.add(new Frame(event,s.armies.stream().map(a -> copy(a,CityArmy.class)).toList()));
    }
}
