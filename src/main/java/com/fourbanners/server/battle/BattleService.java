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
    private final BattleSettlementService settlement;
    private final BalanceService balances;
    private final Clock clock;
    private final CityDefenseService defenses;
    private final org.springframework.transaction.support.TransactionTemplate transaction;
    private static final org.slf4j.Logger LOG=org.slf4j.LoggerFactory.getLogger(BattleService.class);
    private final Map<String, List<BattleDelivery>> emitters = new ConcurrentHashMap<>();

    public BattleService(JdbcTemplate jdbc, ObjectMapper mapper, CityArmyService armies, WorldService world,
                         BattleSettlementService settlement, BalanceService balances, Clock clock, org.springframework.transaction.PlatformTransactionManager manager, CityDefenseService defenses) {
        this.defenses=defenses;
        this.jdbc=jdbc; this.mapper=mapper; this.armies=armies; this.world=world;
        this.settlement=settlement; this.balances=balances; this.clock=clock;
        transaction=new org.springframework.transaction.support.TransactionTemplate(manager);
        transaction.setTimeout(5);
    }

    /** Arrival, admission and checkpoints share the command lock, including across server processes. */
    public void tick() {
        if (armies.hasDueArrivals()) {
            isolated("arrivals", () -> armies.settleArrivals());
        }
        for (String city : jdbc.queryForList(
                "SELECT DISTINCT a.city_id FROM army a JOIN city c ON c.id=a.city_id "
                        + "WHERE a.state->>'destinationCityId' IS NULL "
                        + "AND a.state->>'countryId' IS DISTINCT FROM c.country_id "
                        + "AND NOT EXISTS (SELECT 1 FROM battle b WHERE b.city_id=a.city_id AND b.status='RUNNING') "
                        + "ORDER BY a.city_id", String.class))
            isolated("city " + city, () -> startLocked(city));
        for (Long id : jdbc.queryForList("SELECT id FROM battle WHERE status='RUNNING' AND next_action_at<=? ORDER BY id",
                Long.class, Timestamp.from(clock.instant()))) isolated("battle " + id, () -> advance(id));
    }
    private void isolated(String label,Runnable action) {
        try {transaction.executeWithoutResult(tx->{
            jdbc.execute("SET LOCAL lock_timeout = '500ms'");
            balances.current();armies.lockCommands();action.run();
        });} catch(RuntimeException e) {LOG.warn("Deferred {} after a failed transaction: {}",label,e.getMessage());}
    }

    @Transactional
    public void startIfNeeded(String cityId) {
        balances.current();armies.lockCommands(); armies.settleArrivals(); startLocked(cityId);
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
        List<CityArmy> clearedPlayerArmies = new ArrayList<>();
        for (CityArmy a : field) {
            if (a.countryId.equals(defender) || a.countryId.equals(attacker)) {
                armies.refreshLeader(a);
                a.arrivesAt=null; a.departsAt=null; a.targetX=null; a.targetY=null; a.destinationCityId=null;
                a.marchRoute.clear(); a.nextHopAt=null;
                if (a.ownerId != null) clearedPlayerArmies.add(a);
                participants.add(a);
            } else settlement.returnHome(a);
        }
        armies.saveArmies(clearedPlayerArmies);
        var settings = balances.current().combat().settings(); settings.defenderCountryId=defender;
        settings.cityDefenseLevel=defenses.status(cityId).level();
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
        List<CityArmy> admittedPlayerArmies = new ArrayList<>();
        for (CityArmy a : armies.city(cityId).armies()) if (!known.contains(a.id) && BattleEngine.total(a)>0) {
            if (a.countryId.equals(c.defenderCountryId) || a.countryId.equals(c.attackerCountryId)) {
                armies.refreshLeader(a);
                a.arrivesAt=null; a.departsAt=null; a.targetX=null; a.targetY=null; a.destinationCityId=null;
                a.marchRoute.clear(); a.nextHopAt=null;
                c.state.pending.add(a); c.roster.add(BattleEngine.copy(a,CityArmy.class));
                if (a.ownerId != null) admittedPlayerArmies.add(a);
            } else settlement.returnHome(a);
        }
        armies.saveArmies(admittedPlayerArmies);
        List<CityArmy> prevVisible = c.visible;
        int delay=0; String status="RUNNING";
        while (delay == 0) {
            if (c.cursor == c.frames.size()) {
                if (c.state.outcome != null) {
                    finish(id,cityId,c); status="DONE"; break;
                }
                var step=BattleEngine.step(c.state); c.state=step.state(); c.frames=step.frames(); c.cursor=0;
            }
            var frame=c.frames.get(c.cursor++);
            c.visible=frame.armies(); c.event=frame.event();
            delay=duration(frame.event()); c.durationMs=delay;
            if (c.cursor == c.frames.size() && c.state.turnQueue.isEmpty() && c.state.outcome == null) delay+=10_000;
        }
        if ("RUNNING".equals(status)) {
            persistVisible(cityId, c, prevVisible, false);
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
    private void persistVisible(String cityId, Checkpoint c, List<CityArmy> prevVisible, boolean syncAll) {
        Set<String> alive=new HashSet<>(); c.visible.forEach(a -> alive.add(a.id));
        c.state.armies.forEach(a -> alive.add(a.id));
        Set<String> pending=new HashSet<>(); c.state.pending.forEach(a -> pending.add(a.id));
        Map<String, String> prevPlayerJson = new HashMap<>();
        String prevGarrisonJson = null;
        if (!syncAll && prevVisible != null) {
            List<CityArmy> prevNeutrals = new ArrayList<>();
            for (CityArmy a : prevVisible) {
                if (a.ownerId != null) prevPlayerJson.put(a.id, json(a));
                else prevNeutrals.add(a);
            }
            prevGarrisonJson = json(prevNeutrals);
        }
        List<Object[]> deletes = new ArrayList<>();
        for (CityArmy a : c.roster) {
            if (a.ownerId != null && !alive.contains(a.id) && !pending.contains(a.id)
                    && (syncAll || prevPlayerJson.containsKey(a.id))) {
                deletes.add(new Object[]{a.id});
            }
        }
        if (!deletes.isEmpty()) {
            jdbc.batchUpdate("DELETE FROM army WHERE id=?::uuid", deletes);
        }
        List<Object[]> updates = new ArrayList<>();
        List<CityArmy> neutrals = new ArrayList<>();
        for (CityArmy a : c.visible) {
            if (a.ownerId != null) {
                String currentJson = json(a);
                if (syncAll || !currentJson.equals(prevPlayerJson.get(a.id))) {
                    updates.add(new Object[]{a.cityId, currentJson, a.id});
                }
            } else {
                neutrals.add(a);
            }
        }
        if (!updates.isEmpty()) {
            jdbc.batchUpdate("UPDATE army SET city_id=?,state=?::jsonb WHERE id=?::uuid", updates);
        }
        String currentGarrisonJson = json(neutrals);
        if (syncAll || !currentGarrisonJson.equals(prevGarrisonJson)) {
            jdbc.update("UPDATE city_garrison SET armies=?::jsonb WHERE city_id=?", currentGarrisonJson, cityId);
        }
    }
    /** One final transaction commits ownership, land destruction, survivors and kill credit exactly once. */
    private void finish(long id,String cityId, Checkpoint c) {
        c.visible=copyArmies(c.state.armies); persistVisible(cityId,c,null,true);
        settlement.finish(id,cityId,c);
    }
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
        var owners=c.roster.stream().map(a->a.ownerId).filter(Objects::nonNull).distinct().toList();
        Map<String,String> names=new HashMap<>();
        Map<String,String> leaderNames=new HashMap<>();
        Map<String,String> leaderEnglishNames=new HashMap<>();
        Map<String,String> leaderRarities=new HashMap<>();
        if(!owners.isEmpty()) jdbc.query("SELECT u.id,u.username,l->>'id' AS leader_id,l->>'nameZh' AS name_zh,l->>'name' AS leader_name,l->>'rarity' AS rarity FROM game_user u LEFT JOIN player_state p ON p.user_id=u.id LEFT JOIN LATERAL jsonb_array_elements(p.state->'leaders') l ON true WHERE u.id IN ("+String.join(",",Collections.nCopies(owners.size(),"?"))+")",
                r->{names.put(r.getString("id"),r.getString("username"));String key=r.getString("id")+":"+r.getString("leader_id");leaderNames.put(key,r.getString("name_zh"));leaderEnglishNames.put(key,r.getString("leader_name"));leaderRarities.put(key,r.getString("rarity"));},owners.stream().map(Long::valueOf).toArray());
        var roster=copyArmies(c.roster);
        for(var armies:List.of(state.armies,roster)) for(var army:armies) {
            army.ownerName=names.get(army.ownerId);
            String key=army.ownerId+":"+army.leaderId;
            if(leaderEnglishNames.get(key)!=null) {
                army.name=leaderEnglishNames.get(key);army.nameZh=leaderNames.get(key);army.leaderRarity=leaderRarities.get(key);
            }
        }
        return new Snapshot(id,cityId,status,state,roster,c.event,c.durationMs);
    }
    public SseEmitter stream(String cityId) {
        SseEmitter e=new SseEmitter(60_000L);
        var delivery=new BattleDelivery(e);
        // Keep empty city lists: removing one concurrently with registration can orphan a viewer.
        var list=emitters.computeIfAbsent(cityId,k->new CopyOnWriteArrayList<>()); list.add(delivery);
        Runnable remove=()->{delivery.close();list.remove(delivery);};
        e.onCompletion(remove); e.onTimeout(remove); e.onError(ex->remove.run());
        var snapshot=latest(cityId); if(snapshot!=null) delivery.offer(snapshot);
        return e;
    }
    private void broadcast(String cityId,Snapshot snapshot) {
        for (var delivery : emitters.getOrDefault(cityId,List.of())) delivery.offer(snapshot);
    }
    private String json(Object value) {try{return mapper.writeValueAsString(value);}catch(Exception e){throw new IllegalStateException(e);}}
    private Checkpoint read(String json) {try{return mapper.readValue(json,Checkpoint.class);}catch(Exception e){throw new IllegalStateException(e);}}
}
