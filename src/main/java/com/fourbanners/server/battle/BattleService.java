package com.fourbanners.server.battle;

import java.time.*;
import java.sql.Timestamp;
import java.util.*;
import java.util.concurrent.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fourbanners.server.api.ApiException;
import com.fourbanners.server.balance.BalanceService;
import com.fourbanners.server.economy.*;
import com.fourbanners.server.world.*;

/** Durable orchestration only. BattleEngine also serves isolated simulator requests. */
@Service
public class BattleService {
    public static class Checkpoint {
        public String defenderCountryId, attackerCountryId;
        public BattleEngine.State state;
        public List<CityArmy> roster = new ArrayList<>(), visible = new ArrayList<>();
        public List<BattleEngine.Frame> frames = new ArrayList<>();
        public int cursor, durationMs;
        public Map<String,Object> event;
    }
    public record Snapshot(long id, String cityId, String status, BattleEngine.State state,
                           List<CityArmy> roster, Map<String,Object> event, int durationMs) { }
    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final CityArmyService armies;
    private final WorldService world;
    private final PlayerStateStore players;
    private final BalanceService balances;
    private final Clock clock;
    private final Map<String, List<SseEmitter>> emitters = new ConcurrentHashMap<>();

    public BattleService(JdbcTemplate jdbc, ObjectMapper mapper, CityArmyService armies, WorldService world,
                         PlayerStateStore players, BalanceService balances, Clock clock) {
        this.jdbc=jdbc; this.mapper=mapper; this.armies=armies; this.world=world;
        this.players=players; this.balances=balances; this.clock=clock;
    }

    /** Arrival, admission and checkpoints share the command lock, including across server processes. */
    @Transactional
    public void tick() {
        armies.lockCommands();
        armies.settleArrivals();
        for (String city : jdbc.queryForList("SELECT DISTINCT city_id FROM army WHERE state->>'destinationCityId' IS NULL ORDER BY city_id", String.class))
            startLocked(city);
        for (Long id : jdbc.queryForList("SELECT id FROM battle WHERE status='RUNNING' AND next_action_at<=? ORDER BY id",
                Long.class, Timestamp.from(clock.instant()))) advance(id);
    }

    @Transactional
    public void startIfNeeded(String cityId) {
        armies.lockCommands(); armies.settleArrivals(); startLocked(cityId);
    }
    private void startLocked(String cityId) {
        if (armies.inBattle(cityId)) return;
        var city = world.city(cityId);
        if (city == null) throw ApiException.notFound("CITY_NOT_FOUND", "City not found.");
        String defender = city.countryId() == null ? "neutral" : city.countryId();
        List<CityArmy> field = armies.city(cityId).armies().stream().filter(a -> BattleEngine.total(a)>0).toList();
        String attacker = field.stream().filter(a -> !a.countryId.equals(defender)).map(a -> a.countryId).findFirst().orElse(null);
        if (attacker == null) return;
        Checkpoint c = new Checkpoint(); c.defenderCountryId=defender; c.attackerCountryId=attacker;
        List<CityArmy> participants = new ArrayList<>();
        for (CityArmy a : field) {
            if (a.countryId.equals(defender) || a.countryId.equals(attacker)) {
                a.arrivesAt=null; a.departsAt=null; a.targetX=null; a.targetY=null;
                if (a.ownerId != null) armies.saveArmy(a);
                participants.add(a);
            } else returnHome(a);
        }
        var settings = new BattleEngine.Settings(); settings.defenderCountryId=defender;
        c.state=BattleEngine.create(participants,settings);
        c.roster=copyArmies(c.state.armies); c.visible=copyArmies(c.state.armies);
        jdbc.update("INSERT INTO battle(city_id,status,checkpoint,next_action_at) VALUES (?,'RUNNING',?::jsonb,?)",
                cityId,json(c),Timestamp.from(clock.instant()));
    }

    private void advance(long id) {
        var row = jdbc.queryForMap("SELECT city_id,checkpoint::text AS data FROM battle WHERE id=? AND status='RUNNING' FOR UPDATE",id);
        String cityId=(String)row.get("city_id"); Checkpoint c=read((String)row.get("data"));
        // A newly stationed army is queued once. Only engine round boundaries admit it.
        Set<String> known=new HashSet<>(); c.roster.forEach(a -> known.add(a.id));
        for (CityArmy a : armies.city(cityId).armies()) if (!known.contains(a.id) && BattleEngine.total(a)>0) {
            if (a.countryId.equals(c.defenderCountryId) || a.countryId.equals(c.attackerCountryId)) {
                a.arrivesAt=null; a.departsAt=null; a.targetX=null; a.targetY=null;
                c.state.pending.add(a); c.roster.add(BattleEngine.copy(a,CityArmy.class));
                if (a.ownerId != null) armies.saveArmy(a);
            } else returnHome(a);
        }
        int delay=0; String status="RUNNING";
        while (delay == 0) {
            if (c.cursor == c.frames.size()) {
                if (c.state.outcome != null) {
                    finish(cityId,c); status="DONE"; break;
                }
                var step=BattleEngine.step(c.state); c.state=step.state(); c.frames=step.frames(); c.cursor=0;
            }
            var frame=c.frames.get(c.cursor++);
            c.visible=frame.armies(); c.event=frame.event();
            delay=duration(frame.event()); c.durationMs=delay;
            if (c.cursor == c.frames.size() && c.state.turnQueue.isEmpty() && c.state.outcome == null) delay+=10_000;
            persistVisible(cityId,c);
        }
        jdbc.update("UPDATE battle SET checkpoint=?::jsonb,current_turn=?,status=?,next_action_at=?, "
                        + "ended_at=CASE WHEN ?='DONE' THEN ? ELSE ended_at END WHERE id=?",
                json(c),c.state.round,status,Timestamp.from(clock.instant().plusMillis(delay)),status,Timestamp.from(clock.instant()),id);
        Snapshot snapshot=snapshot(id,cityId,status,c);
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override public void afterCommit() { broadcast(cityId,snapshot); }
        });
    }

    private int duration(Map<String,Object> event) {
        return switch ((String)event.get("kind")) {
            case "ATTACK" -> 2000;
            case "MOVE" -> (((List<?>)event.get("path")).size()-1)*500;
            case "NO_FOOD_FOCUS" -> 1000;
            case "TURN_START" -> 250;
            default -> 0;
        };
    }
    private void persistVisible(String cityId, Checkpoint c) {
        Set<String> alive=new HashSet<>(); c.visible.forEach(a -> alive.add(a.id));
        c.state.armies.forEach(a -> alive.add(a.id));
        Set<String> pending=new HashSet<>(); c.state.pending.forEach(a -> pending.add(a.id));
        for (CityArmy a : c.roster) if (a.ownerId != null && !alive.contains(a.id) && !pending.contains(a.id))
            jdbc.update("DELETE FROM army WHERE id=?::uuid",a.id);
        for (CityArmy a : c.visible) if (a.ownerId != null) armies.saveArmy(a);
        jdbc.update("UPDATE city_garrison SET armies=?::jsonb WHERE city_id=?",
                json(c.visible.stream().filter(a -> a.ownerId == null).toList()),cityId);
    }
    /** One final transaction commits ownership, land destruction, survivors and kill credit exactly once. */
    private void finish(String cityId, Checkpoint c) {
        String winner=c.state.outcome.winner().equals("DEFENDER") ? c.defenderCountryId : c.attackerCountryId;
        c.visible=copyArmies(c.state.armies); persistVisible(cityId,c);
        boolean captured=!winner.equals(c.defenderCountryId);
        Map<Long,Long> kills=new HashMap<>();
        Map<String,CityArmy> roster=new HashMap<>(); c.roster.forEach(a -> roster.put(a.id,a));
        for (var event : c.state.log) if ("ATTACK".equals(event.get("kind"))) {
            CityArmy a=roster.get((String)event.get("armyId"));
            if (a != null && a.ownerId != null) kills.merge(Long.parseLong(a.ownerId),((Number)event.get("kills")).longValue(),Long::sum);
        }
        var balance=balances.current();
        for (Long user : jdbc.queryForList("SELECT user_id FROM player_state ORDER BY user_id FOR UPDATE",Long.class)) {
            var player=players.lockAndLoad(user); var state=player.state();
            boolean losesLand=captured && !winner.equals(player.countryId()) && state.lands.stream().anyMatch(l -> l.cityId.equals(cityId));
            if (!losesLand && !kills.containsKey(user)) continue;
            Production.settle(state,balance,world.multipliers(),clock.instant());
            state.kills+=kills.getOrDefault(user,0L);
            if (losesLand) {
                Set<String> lost=new HashSet<>(); state.lands.removeIf(l -> { if (!l.cityId.equals(cityId)) return false; lost.add(l.id); return true; });
                state.jobs.removeIf(j -> lost.contains(j.landId) || lost.contains(j.targetLandId));
            }
            players.save(user,state);
        }
        if (captured) {
            jdbc.update("UPDATE city SET country_id=?,neutral_soldiers=0 WHERE id=?",winner,cityId);
            jdbc.update("DELETE FROM city_garrison WHERE city_id=?",cityId);
        }
        // Defeated surviving attackers and waiting troops leave, rather than restart the same war.
        for (CityArmy a : concat(c.state.armies,c.state.pending)) if (!a.countryId.equals(winner) && a.ownerId != null) returnHome(a);
    }
    private void returnHome(CityArmy a) {
        var map=world.world(); Map<String,List<String>> routes=new HashMap<>();
        for (var r : map.routes()) { routes.computeIfAbsent(r.from(),k->new ArrayList<>()).add(r.to()); routes.computeIfAbsent(r.to(),k->new ArrayList<>()).add(r.from()); }
        Set<String> friendly=new HashSet<>(); for (var city : map.cities()) if (a.countryId.equals(city.countryId())) friendly.add(city.id());
        Map<String,Integer> distance=new LinkedHashMap<>(); ArrayDeque<String> queue=new ArrayDeque<>(); distance.put(a.cityId,0); queue.add(a.cityId);
        String destination=null;
        while (!queue.isEmpty()) {
            String city=queue.remove(); if (friendly.contains(city) && !city.equals(a.cityId)) { destination=city; break; }
            for (String next : routes.getOrDefault(city,List.of())) if (!distance.containsKey(next)) { distance.put(next,distance.get(city)+1); queue.add(next); }
        }
        if (destination == null) { jdbc.update("DELETE FROM army WHERE id=?::uuid",a.id); return; }
        a.destinationCityId=destination; a.targetX=10; a.targetY=10; a.departsAt=clock.instant();
        a.arrivesAt=a.departsAt.plusSeconds((long)distance.get(destination)*balances.current().rules().travelSecondsPerRoute().get(a.type));
        a.foodDepleted=false; armies.saveArmy(a);
    }
    private List<CityArmy> concat(List<CityArmy> a,List<CityArmy> b) { var result=new ArrayList<>(a);result.addAll(b);return result; }
    private List<CityArmy> copyArmies(List<CityArmy> a) { return new ArrayList<>(a.stream().map(v->BattleEngine.copy(v,CityArmy.class)).toList()); }
    public Snapshot latest(String cityId) {
        var rows=jdbc.queryForList("SELECT id,status,checkpoint::text AS data FROM battle WHERE city_id=? AND checkpoint IS NOT NULL ORDER BY id DESC LIMIT 1",cityId);
        if (rows.isEmpty()) return null;
        var row=rows.getFirst(); return snapshot(((Number)row.get("id")).longValue(),cityId,(String)row.get("status"),read((String)row.get("data")));
    }
    private Snapshot snapshot(long id,String cityId,String status,Checkpoint c) {
        var state=BattleEngine.copy(c.state,BattleEngine.State.class); state.armies=copyArmies(c.visible);
        long seq=c.event == null ? 0 : ((Number)c.event.get("seq")).longValue();
        state.log.removeIf(e -> ((Number)e.get("seq")).longValue()>seq);
        if (!status.equals("DONE")) state.outcome=null;
        return new Snapshot(id,cityId,status,state,c.roster,c.event,c.durationMs);
    }
    public SseEmitter stream(String cityId) {
        SseEmitter e=new SseEmitter(60_000L); var list=emitters.computeIfAbsent(cityId,k->new CopyOnWriteArrayList<>()); list.add(e);
        Runnable remove=()->{list.remove(e);if(list.isEmpty())emitters.remove(cityId,list);};
        e.onCompletion(remove); e.onTimeout(remove); e.onError(ex->remove.run());
        var snapshot=latest(cityId); if(snapshot!=null) try { e.send(snapshot); } catch(Exception ex) {remove.run();}
        return e;
    }
    private void broadcast(String cityId,Snapshot snapshot) {
        for (var e : emitters.getOrDefault(cityId,List.of())) try {e.send(snapshot);} catch(Exception ex) {e.complete();}
    }
    private String json(Object value) {try{return mapper.writeValueAsString(value);}catch(Exception e){throw new IllegalStateException(e);}}
    private Checkpoint read(String json) {try{return mapper.readValue(json,Checkpoint.class);}catch(Exception e){throw new IllegalStateException(e);}}
}
