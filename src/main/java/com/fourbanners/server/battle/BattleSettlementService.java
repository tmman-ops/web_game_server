package com.fourbanners.server.battle;

import java.time.Clock;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import com.fourbanners.server.balance.BalanceService;
import com.fourbanners.server.economy.*;
import com.fourbanners.server.world.*;

/** World and player consequences, called within the battle's final checkpoint transaction. */
@Service
public class BattleSettlementService {
    private final JdbcTemplate jdbc;
    private final CityArmyService armies;
    private final WorldService world;
    private final PlayerStateStore players;
    private final BalanceService balances;
    private final Clock clock;
    private final CityDefenseService defenses;
    private final CountryRelationService relations;
    private final com.fasterxml.jackson.databind.ObjectMapper mapper;
    public BattleSettlementService(JdbcTemplate jdbc,CityArmyService armies,WorldService world,
            PlayerStateStore players,BalanceService balances,Clock clock,com.fasterxml.jackson.databind.ObjectMapper mapper,
            CityDefenseService defenses,CountryRelationService relations) {
        this.defenses=defenses;
        this.relations=relations;
        this.jdbc=jdbc;this.armies=armies;this.world=world;this.players=players;this.balances=balances;this.clock=clock;
        this.mapper=mapper;
    }
    public void finish(long battleId,String cityId,BattleService.Checkpoint c) {
        String winner=c.state.outcome.winner().equals("DEFENDER") ? c.defenderCountryId : c.attackerCountryId;
        boolean captured=!winner.equals(c.defenderCountryId);
        Map<Long,Long> kills=new HashMap<>();
        Map<String,Long> armyKills=new HashMap<>();
        Map<String,CityArmy> roster=new HashMap<>(); c.roster.forEach(a -> roster.put(a.id,a));
        for (var event : c.state.log) if ("ATTACK".equals(event.get("kind"))) {
            CityArmy a=roster.get((String)event.get("armyId"));
            if(a!=null)armyKills.merge(a.id,((Number)event.get("kills")).longValue(),Long::sum);
            if (a != null && a.ownerId != null) kills.merge(Long.parseLong(a.ownerId),((Number)event.get("kills")).longValue(),Long::sum);
        }
        var balance=balances.current();
        Set<String> pending=new HashSet<>();c.state.pending.forEach(a->pending.add(a.id));
        var participants=c.roster.stream().filter(a->!pending.contains(a.id)).toList();
        Set<Long> affected=new TreeSet<>();
        participants.stream().filter(a->a.ownerId!=null).forEach(a->affected.add(Long.parseLong(a.ownerId)));
        if(captured)affected.addAll(jdbc.queryForList("SELECT user_id FROM player_state WHERE country_id<>? AND EXISTS(SELECT 1 FROM jsonb_array_elements(state->'lands') l WHERE l->>'cityId'=?)",Long.class,winner,cityId));
        Map<String,CityArmy> survivors=new HashMap<>();c.state.armies.forEach(a->survivors.put(a.id,a));
        var countryStats=List.of(c.defenderCountryId,c.attackerCountryId).stream().map(country->{
            var troops=participants.stream().filter(a->a.countryId.equals(country)).toList();
            long start=troops.stream().mapToLong(BattleEngine::total).sum();
            long remaining=troops.stream().mapToLong(a->survivors.containsKey(a.id)?BattleEngine.total(survivors.get(a.id)):0).sum();
            return Map.of("countryId",country,"soldiers",start,"survivors",remaining,"losses",start-remaining,"kills",troops.stream().mapToLong(a->armyKills.getOrDefault(a.id,0L)).sum());
        }).toList();
        for (Long user : affected) {
            var player=players.lockAndLoad(user); var state=player.state();
            boolean losesLand=captured && !winner.equals(player.countryId()) && state.lands.stream().anyMatch(l -> l.cityId.equals(cityId));
            Production.settle(state,balance,world.multipliers(),clock.instant());
            int oldLevel=state.level;
            state.kills+=kills.getOrDefault(user,0L);
            state.level=Math.max(state.level,Progression.level(state.kills,Progression.PLAYER_BASE));
            Map<String,Integer> oldLeaderLevels=new HashMap<>();
            state.leaders.forEach(l->oldLeaderLevels.put(l.id,l.level));
            for(var leader:state.leaders) {
                long credited=participants.stream().filter(a->Long.toString(user).equals(a.ownerId) && leader.id.equals(a.leaderId)).mapToLong(a->armyKills.getOrDefault(a.id,0L)).sum();
                Progression.credit(leader,credited);
            }
            jdbc.update("UPDATE alliance SET kills=kills+? WHERE id=(SELECT alliance_id FROM alliance_member WHERE user_id=?)",kills.getOrDefault(user,0L),user);
            if (losesLand) {
                Set<String> lost=new HashSet<>(); state.lands.removeIf(l -> { if (!l.cityId.equals(cityId)) return false; lost.add(l.id); return true; });
                state.jobs.removeIf(j -> lost.contains(j.landId) || lost.contains(j.targetLandId));
            }
            players.save(user,state);
            var own=participants.stream().filter(a->Long.toString(user).equals(a.ownerId)).toList();
            if(!own.isEmpty()) {
                List<Map<String,Object>> armyReports=new ArrayList<>();
                for(var a:own) {
                    var survivor=survivors.get(a.id);long remaining=survivor==null?0:BattleEngine.total(survivor);
                    var leader=state.leaders.stream().filter(l->l.id.equals(a.leaderId)).findFirst().orElse(null);
                    Map<String,Object> report=new LinkedHashMap<>();
                    report.put("armyId",a.id);report.put("leaderId",a.leaderId);report.put("name",a.name);report.put("type",a.type);
                    report.put("soldiers",BattleEngine.total(a));report.put("survivors",remaining);report.put("losses",BattleEngine.total(a)-remaining);
                    report.put("kills",armyKills.getOrDefault(a.id,0L));
                    // Food consumption comes from attack events, not remaining supplies lost with a destroyed army.
                    double used=c.state.log.stream().filter(e->"ATTACK".equals(e.get("kind"))&&a.id.equals(e.get("armyId"))).mapToDouble(e->((Number)e.getOrDefault("foodSpent",0)).doubleValue()).sum();
                    report.put("foodUsed",used);report.put("levelBefore",oldLeaderLevels.getOrDefault(a.leaderId,1));report.put("levelAfter",leader==null?1:leader.level);
                    armyReports.add(report);
                }
                Map<String,Object> report=new LinkedHashMap<>();
                report.put("battleId",battleId);report.put("cityId",cityId);report.put("endedAt",clock.instant().toString());
                report.put("winnerCountryId",winner);report.put("won",own.getFirst().countryId.equals(winner));
                report.put("reason",c.state.outcome.reason());report.put("rounds",c.state.outcome.round());report.put("countries",countryStats);
                report.put("kills",kills.getOrDefault(user,0L));report.put("levelBefore",oldLevel);report.put("levelAfter",state.level);report.put("armies",armyReports);
                jdbc.update("INSERT INTO battle_report(battle_id,user_id,city_id,created_at,report) VALUES (?,?,?,?,?::jsonb)",battleId,user,cityId,java.sql.Timestamp.from(clock.instant()),json(report));
            }
        }
        if (captured) {
            jdbc.update("UPDATE city SET country_id=?,neutral_soldiers=0 WHERE id=?",winner,cityId);
            jdbc.update("DELETE FROM city_garrison WHERE city_id=?",cityId);
        }
        defenses.battleEnded(cityId,captured);
        relations.recordBattle(c.defenderCountryId, c.attackerCountryId, captured);
        for (CityArmy a : java.util.stream.Stream.concat(c.state.armies.stream(),c.state.pending.stream()).toList())
            if (!a.countryId.equals(winner) && a.ownerId != null) returnHome(a);
    }
    private String json(Object value){try{return mapper.writeValueAsString(value);}catch(Exception e){throw new IllegalStateException(e);}}
    public void returnHome(CityArmy a) {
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
        a.marchRoute.clear(); a.nextHopAt=null;
        a.arrivesAt=a.departsAt.plusSeconds((long)distance.get(destination)*balances.current().rules().travelSecondsPerRoute().get(a.type));
        a.foodDepleted=false; armies.saveArmy(a);
    }
}
