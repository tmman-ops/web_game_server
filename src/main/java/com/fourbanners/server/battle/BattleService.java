package com.fourbanners.server.battle;

import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fourbanners.server.world.CityArmy;
import com.fourbanners.server.world.CityArmyService;

@Service
public class BattleService {
    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final CityArmyService armies;
    private final Map<String, List<SseEmitter>> emitters = new ConcurrentHashMap<>();
    private final ExecutorService exec = Executors.newCachedThreadPool();

    public BattleService(JdbcTemplate jdbc, ObjectMapper mapper, CityArmyService armies) {
        this.jdbc = jdbc; this.mapper = mapper; this.armies = armies;
    }

    
    /** Called periodically or on arrival to auto-start battles. */
    public void checkAndStart(String cityId) {
        Integer mixed = jdbc.queryForObject("""
            SELECT count(DISTINCT state->>'countryId') FROM army
            WHERE city_id = ? AND state->>'destinationCityId' IS NULL
            """, Integer.class, cityId);
        if (mixed != null && mixed >= 2) startIfNeeded(cityId);
    }
    public void startIfNeeded(String cityId) {
        Integer running = jdbc.queryForObject(
            "SELECT count(*) FROM battle WHERE city_id = ? AND status = 'RUNNING'", Integer.class, cityId);
        if (running != null && running > 0) return;
        jdbc.update("INSERT INTO battle(city_id, status) VALUES (?, 'RUNNING')", cityId);
        exec.submit(() -> runBattle(cityId));
    }

    private void runBattle(String cityId) {
        try {
            Long battleId = jdbc.queryForObject(
                "SELECT id FROM battle WHERE city_id = ? AND status = 'RUNNING' ORDER BY id DESC LIMIT 1",
                Long.class, cityId);
            List<CityArmy> all = loadArmies(cityId);
            int turn = 0;
            while (hasTwoCountries(all) && turn < 100) {
                turn++;
                var events = BattleEngine.run(all, 1);
                for (var ev : events) {
                    Map<String, Object> m = Map.of("type", ev.type(), "turn", ev.turn(), "kills", ev.kills(), "durationMs", ev.durationMs());
                    appendEvent(battleId, m);
                    broadcast(cityId, m);
                    Thread.sleep(ev.durationMs());
                }
            }
            persistResults(cityId, all);
            jdbc.update("UPDATE battle SET status = 'DONE', ended_at = now() WHERE id = ?", battleId);
            broadcast(cityId, Map.of("type", "ended", "turn", turn));
        } catch (Exception e) {
            System.err.println("[BattleService] " + e);
        }
    }

    private List<CityArmy> loadArmies(String cityId) {
        List<CityArmy> all = new ArrayList<>();
        all.addAll(jdbc.query("SELECT state::text FROM army WHERE city_id = ? AND state->>'destinationCityId' IS NULL",
            (rs, i) -> { try { return mapper.readValue(rs.getString(1), CityArmy.class); } catch (Exception e) { return null; } }, cityId));
        try {
            String json = jdbc.queryForObject("SELECT armies::text FROM city_garrison WHERE city_id = ?", String.class, cityId);
            if (json != null) all.addAll(mapper.readValue(json, new com.fasterxml.jackson.core.type.TypeReference<List<CityArmy>>() {}));
        } catch (Exception ignored) {}
        return all.stream().filter(Objects::nonNull).toList();
    }

    private boolean hasTwoCountries(List<CityArmy> armies) {
        return armies.stream().map(a -> a.countryId).distinct().count() >= 2;
    }

    private Map<String, Object> simulateTurn(List<CityArmy> armies, int turn) {
        long[] atk = {4, 6, 9, 13}, hp = {20, 28, 38, 50};
        for (CityArmy a : armies) {
            if (a.slots.isEmpty()) continue;
            CityArmy def = null;
            for (CityArmy o : armies) if (!o.countryId.equals(a.countryId) && !o.slots.isEmpty()) { def = o; break; }
            if (def == null) continue;
            boolean counter = isCounter(a.type, def.type);
            double mult = (a.attack / 50.0) * (counter ? 1.5 : 1.0);
            var front = def.slots.get(0);
            long kills = Math.min(front.count(), (long)(front.count() * atk[Math.min(front.tier()-1,3)] * mult / Math.max(1, hp[Math.min(front.tier()-1,3)])));
            if (kills > 0) {
                def.slots.set(0, new CityArmy.Slot(front.tier(), front.count() - kills));
                if (def.slots.get(0).count() <= 0) def.slots.remove(0);
            }
        }
        return Map.of("type", "turn", "turn", turn, "armies", armies.size());
    }
    private boolean isCounter(String a, String d) {
        return ("INFANTRY".equals(a) && "ARCHER".equals(d)) || ("ARCHER".equals(a) && "CAVALRY".equals(d)) || ("CAVALRY".equals(a) && "INFANTRY".equals(d));
    }

    private long eventDuration(Map<String, Object> event) {
        return 2000; // ATTACK_MS default
    }

    private void appendEvent(Long battleId, Map<String, Object> event) {
        try {
            jdbc.update("UPDATE battle SET events = events || ?::jsonb, current_turn = current_turn + 1 WHERE id = ?",
                mapper.writeValueAsString(event), battleId);
        } catch (Exception ignored) {}
    }

    private void broadcast(String cityId, Object data) {
        List<SseEmitter> list = emitters.getOrDefault(cityId, List.of());
        for (SseEmitter e : list) {
            try { e.send(data); } catch (Exception ex) { list.remove(e); }
        }
    }

    private void persistResults(String cityId, List<CityArmy> armies) {
        var garrison = new ArrayList<CityArmy>();
        for (CityArmy a : armies) {
            if (a.id != null && a.id.startsWith(cityId + "-neutral")) {
                if (!a.slots.isEmpty()) garrison.add(a);
            } else if (a.slots.isEmpty()) {
                jdbc.update("DELETE FROM army WHERE id = ?::uuid", a.id);
            } else {
                try { jdbc.update("UPDATE army SET state = ?::jsonb WHERE id = ?::uuid", mapper.writeValueAsString(a), a.id); } catch (Exception ignored) {}
            }
        }
        try { jdbc.update("UPDATE city_garrison SET armies = ?::jsonb WHERE city_id = ?", mapper.writeValueAsString(garrison), cityId); } catch (Exception ignored) {}
    }

    public SseEmitter stream(String cityId) {
        SseEmitter emitter = new SseEmitter(0L);
        emitters.computeIfAbsent(cityId, k -> new CopyOnWriteArrayList<>()).add(emitter);
        emitter.onCompletion(() -> emitters.getOrDefault(cityId, List.of()).remove(emitter));
        // Send current state
        try {
            var row = jdbc.queryForMap("SELECT events, current_turn, status FROM battle WHERE city_id = ? ORDER BY id DESC LIMIT 1", cityId);
            emitter.send(Map.of("type", "snapshot", "turn", row.get("current_turn"), "status", row.get("status"), "events", row.get("events")));
        } catch (Exception ignored) {}
        return emitter;
    }
}
