package com.fourbanners.server.battle;

import java.util.*;
import com.fourbanners.server.world.CityArmy;

/** Port of engine.ts rules: turn order, movement, range, food, counters, multi-round. */
public class BattleEngine {
    public static final int[] TIER_ATTACK = {4, 6, 9, 13};
    public static final int[] TIER_HP = {20, 28, 38, 50};
    public static final int ATTACK_MS = 2000;
    public static final int MOVE_MS = 500;
    public static final int ROUND_GAP_MS = 10000;
    public static final int FOOD_PER = 1;
    public static final Map<String, Integer> MOVEMENT = Map.of("INFANTRY", 3, "CAVALRY", 6, "ARCHER", 3);
    public static final Map<String, Integer> RANGE = Map.of("INFANTRY", 1, "CAVALRY", 1, "ARCHER", 2);

    public record Event(String type, int turn, String attackerId, String defenderId, long kills, int durationMs, String note) {}

    public static List<Event> run(List<CityArmy> armies, int maxRounds) {
        List<Event> events = new ArrayList<>();
        Set<String> depleted = new HashSet<>();
        int turn = 0;
        while (hasTwoSides(armies) && turn < maxRounds) {
            turn++;
            var order = new ArrayList<>(armies);
            order.sort((a, b) -> b.speed != a.speed ? Integer.compare(b.speed, a.speed) : a.id.compareTo(b.id));
            for (CityArmy atk : order) {
                if (atk.slots.isEmpty()) continue;
                if (depleted.contains(atk.id)) {
                    events.add(new Event("no_food", turn, atk.id, null, 0, 1000, ""));
                    continue;
                }
                CityArmy def = nearestEnemy(atk, armies);
                if (def == null || def.slots.isEmpty()) continue;
                int dist = Math.abs(def.x - atk.x) + Math.abs(def.y - atk.y);
                int range = RANGE.getOrDefault(atk.type, 1);
                int move = MOVEMENT.getOrDefault(atk.type, 3);
                // Move closer if out of range
                if (dist > range && move > 0) {
                    int steps = Math.min(move, dist - range);
                    int dx = Integer.signum(def.x - atk.x), dy = Integer.signum(def.y - atk.y);
                    for (int i = 0; i < steps; i++) {
                        if (Math.abs(def.x - atk.x) >= Math.abs(def.y - atk.y)) atk.x += dx; else atk.y += dy;
                    }
                    events.add(new Event("move", turn, atk.id, null, steps, steps * MOVE_MS, ""));
                    dist = Math.abs(def.x - atk.x) + Math.abs(def.y - atk.y);
                }
                if (dist > range) continue;
                // Food check
                long cost = atk.slots.stream().mapToLong(s -> s.count() * FOOD_PER).sum();
                if (atk.food < cost) { depleted.add(atk.id); events.add(new Event("no_food", turn, atk.id, null, 0, 1000, "")); continue; }
                atk.food -= cost;
                // Attack
                boolean counter = isCounter(atk.type, def.type);
                double mult = (atk.attack / 50.0) * (counter ? 1.5 : 1.0);
                var front = def.slots.get(0);
                long dmg = (long) (front.count() * TIER_ATTACK[Math.min(front.tier()-1, 3)] * mult);
                long kills = Math.min(front.count(), dmg / Math.max(1, TIER_HP[Math.min(front.tier()-1, 3)]));
                if (kills > 0) {
                    def.slots.set(0, new CityArmy.Slot(front.tier(), front.count() - kills));
                    if (def.slots.get(0).count() <= 0) def.slots.remove(0);
                    events.add(new Event("attack", turn, atk.id, def.id, kills, ATTACK_MS, counter ? "counter" : ""));
                }
            }
            events.add(new Event("round_end", turn, null, null, 0, ROUND_GAP_MS, ""));
        }
        events.add(new Event("ended", turn, null, null, 0, 0, winner(armies)));
        return events;
    }

    private static boolean hasTwoSides(List<CityArmy> armies) {
        return armies.stream().filter(a -> !a.slots.isEmpty()).map(a -> a.countryId).distinct().count() >= 2;
    }

    private static CityArmy nearestEnemy(CityArmy atk, List<CityArmy> armies) {
        CityArmy best = null; int bestDist = Integer.MAX_VALUE;
        for (CityArmy o : armies) {
            if (o.countryId.equals(atk.countryId) || o.slots.isEmpty()) continue;
            int d = Math.abs(o.x - atk.x) + Math.abs(o.y - atk.y);
            if (d < bestDist || (d == bestDist && (best == null || o.id.compareTo(best.id) < 0))) { best = o; bestDist = d; }
        }
        return best;
    }

    private static boolean isCounter(String a, String d) {
        return ("INFANTRY".equals(a) && "ARCHER".equals(d)) || ("ARCHER".equals(a) && "CAVALRY".equals(d)) || ("CAVALRY".equals(a) && "INFANTRY".equals(d));
    }

    private static String winner(List<CityArmy> armies) {
        var sides = armies.stream().filter(a -> !a.slots.isEmpty()).map(a -> a.countryId).distinct().toList();
        return sides.size() == 1 ? sides.get(0) : "draw";
    }
}
