package com.fourbanners.server.ai;

import java.time.*;
import java.sql.Timestamp;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fourbanners.server.alliance.AllianceService;
import com.fourbanners.server.api.ApiException;
import com.fourbanners.server.balance.BalanceService;
import com.fourbanners.server.world.*;

/** Rules-based cooperation. Reads public military state, never opponents' economy or private orders. */
@Service
public class AllianceAiService {
    public static final int MIN_SOLDIERS = 500;
    public static final int TARGET_FOOD_ROUNDS = 15;
    static double requiredFood(CityArmy army, int participatingArmies) {
        return foodPerRound(army) * (participatingArmies >= 40 ? TARGET_FOOD_ROUNDS : 10);
    }
    static double targetFood(CityArmy army, int participatingArmies) {
        return foodPerRound(army) * (participatingArmies >= 40 ? 25 : TARGET_FOOD_ROUNDS);
    }
    private static double foodPerRound(CityArmy army) {
        return army.slots.stream().mapToLong(CityArmy.Slot::count).sum() * new com.fourbanners.server.battle.BattleEngine.Settings().foodPerSoldier;
    }
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(AllianceAiService.class);
    private static final Duration DECISION_INTERVAL = Duration.ofMinutes(30);
    private static final int PLAYERS_PER_ALLIANCE = 6;
    private static final int MAX_SOCIAL_BOTS_PER_TICK = 20;
    private static final int MAX_PLANS_PER_TICK = 10;
    private final JdbcTemplate jdbc;
    private final AllianceService alliances;
    private final CityArmyService armies;
    private final WorldService world;
    private final BalanceService balances;
    private final ObjectMapper mapper;
    private final Clock clock;
    private final TransactionTemplate tx;
    private final TransactionTemplate nested;
    private final CityDefenseService defenses;
    public AllianceAiService(JdbcTemplate jdbc,AllianceService alliances,CityArmyService armies,WorldService world,
                             BalanceService balances,ObjectMapper mapper,Clock clock,PlatformTransactionManager tm,CityDefenseService defenses) {
        this.defenses=defenses;
        this.jdbc=jdbc;this.alliances=alliances;this.armies=armies;this.world=world;this.balances=balances;this.mapper=mapper;this.clock=clock;
        tx=new TransactionTemplate(tm);tx.setTimeout(5);
        nested=new TransactionTemplate(tm);nested.setPropagationBehavior(TransactionDefinition.PROPAGATION_NESTED);
    }
    /** Isolated short transactions prevent one slow alliance or lock conflict from rolling back other alliances' orders. */
    public void tick() {
        runUnit("settleArrivals", () -> {
            balances.current();
            armies.lockCommands();
            armies.settleArrivals();
        });
        for(long bot:jdbc.queryForList("SELECT user_id FROM ai_bot WHERE next_alliance_at<=? ORDER BY next_alliance_at,ordinal LIMIT ?",
                Long.class,Timestamp.from(clock.instant()),MAX_SOCIAL_BOTS_PER_TICK)) {
            runUnit("chooseAlliance:" + bot, () -> {
                balances.current();
                armies.lockCommands();
                String reason=chooseAlliance(bot);
                jdbc.update("UPDATE ai_bot SET next_alliance_at=?,last_alliance_reason=? WHERE user_id=?",
                        Timestamp.from(clock.instant().plus(DECISION_INTERVAL)),reason,bot);
            });
        }
        Set<Long> handledOrders = new HashSet<>();
        for(long id:jdbc.queryForList("SELECT DISTINCT alliance_id FROM alliance_order WHERE status='ACTIVE' ORDER BY alliance_id",Long.class)) {
            handledOrders.add(id);
            runUnit("activeOrders:" + id, () -> {
                balances.current();
                armies.lockCommands();
                processActiveOrders(alliances.group(id));
            });
        }
        for(long id:jdbc.queryForList("SELECT a.id FROM alliance a JOIN game_user u ON u.id=a.leader_id WHERE u.is_bot AND a.next_plan_at<=? ORDER BY a.next_plan_at,a.id LIMIT ?",
                Long.class,Timestamp.from(clock.instant()),MAX_PLANS_PER_TICK)) {
            runUnit("plan:" + id, () -> {
                balances.current();
                armies.lockCommands();
                var group=alliances.group(id);
                Instant next=jdbc.queryForObject("SELECT next_plan_at FROM alliance WHERE id=?",Timestamp.class,id).toInstant();
                if(clock.instant().isBefore(next)) return;
                recruit(group);
                boolean hadActive = alliances.orders(id).stream().anyMatch(o->o.status().equals("ACTIVE"));
                String reason = hadActive ? "Keep the active objective." : plan(group);
                jdbc.update("UPDATE alliance SET last_plan_at=?,next_plan_at=?,last_plan_reason=? WHERE id=?",
                        Timestamp.from(clock.instant()),Timestamp.from(clock.instant().plus(DECISION_INTERVAL)),reason,id);
                if(!hadActive || !handledOrders.contains(id)) {
                    processActiveOrders(group);
                }
            });
        }
    }

    private void runUnit(String label, Runnable work) {
        try {
            tx.executeWithoutResult(status -> {
                jdbc.execute("SET LOCAL lock_timeout = '1000ms'");
                work.run();
            });
        } catch (Exception e) {
            log.warn("Alliance AI unit {} skipped: {}", label, e.getMessage());
        }
    }

    private void processActiveOrders(AllianceService.Group group) {
        for(var order:alliances.orders(group.id()).stream().filter(o->o.status().equals("ACTIVE")).sorted(Comparator.comparingInt(AllianceService.Order::priority).reversed().thenComparingLong(AllianceService.Order::id)).toList()) {
            var target=world.city(order.cityId());
            boolean friendly=group.countryId().equals(target.countryId());
            if((order.kind().equals("ATTACK") && friendly) || (!order.kind().equals("ATTACK") && !friendly)) {
                end(order, friendly?"COMPLETED":"INVALIDATED","Target ownership changed; existing travel continues.");
                continue;
            }
            if(!clock.instant().isBefore(order.expiresAt())) {
                end(order,"EXPIRED","Arrival window ended; existing travel and combat continue.");continue;
            }
            // Donation requests guide each player's economy decision, never deploy armies.
            if(order.kind().equals("DONATE")) {
                if(jdbc.queryForObject("SELECT defense_donations FROM city WHERE id=?",Long.class,order.cityId())>=200000)
                    end(order,"COMPLETED","City defense fully funded.");
                continue;
            }
            Instant review=jdbc.queryForObject("SELECT next_review_at FROM alliance_order WHERE id=?",Timestamp.class,order.id()).toInstant();
            if(!clock.instant().isBefore(review) && (!order.kind().equals("ATTACK") || clock.instant().isBefore(order.arriveAt()))) {
                assess(group,order);
                jdbc.update("UPDATE alliance_order SET next_review_at=? WHERE id=?",Timestamp.from(clock.instant().plusSeconds(30)),order.id());
            }
            execute(group,order);
        }
    }

    /** Social decisions use country population and public alliance summaries, not enemy private state. */
    private String chooseAlliance(long bot) {
        var personality=AiPersonality.valueOf(jdbc.queryForObject("SELECT personality FROM ai_bot WHERE user_id=?",String.class,bot));
        var groups=alliances.list(bot);
        Long joined=alliances.membership(bot);
        var current=joined==null?null:alliances.group(joined);
        if(current!=null) {
            if(current.leaderId()==bot) return "Stay: already leading an alliance.";
            if(!Boolean.TRUE.equals(jdbc.queryForObject("SELECT is_bot FROM game_user WHERE id=?",Boolean.class,current.leaderId())))
                return "Stay: preserve membership of the human-led alliance.";
            if(alliances.orders(current.id()).stream().anyMatch(o->o.status().equals("ACTIVE"))) return "Stay: the alliance has an active objective.";
            if(current.members()<4) return "Stay: help the current alliance grow.";
        }
        int population=jdbc.queryForObject("SELECT count(*) FROM player_state WHERE country_id=?",Integer.class,alliances.country(bot));
        int desired=Math.max(1,(population+PLAYERS_PER_ALLIANCE-1)/PLAYERS_PER_ALLIANCE);
        boolean founder=Set.of(AiPersonality.EXPANDER,AiPersonality.VANGUARD,AiPersonality.TACTICIAN,AiPersonality.RIDER).contains(personality);
        var available=groups.stream().filter(g->alliances.canJoin(bot,g)).toList();
        if((groups.size()<desired && founder) || (current==null && available.isEmpty())) {
            if(current!=null) alliances.leave(bot);
            int ordinal=jdbc.queryForObject("SELECT ordinal FROM ai_bot WHERE user_id=?",Integer.class,bot);
            String countryName=jdbc.queryForObject("SELECT name_zh FROM country WHERE id=?",String.class,alliances.country(bot));
            alliances.create(bot,countryName+"·遠征軍團·"+ordinal);
            return "Founded an alliance: country growth or lack of available membership space.";
        }
        var preferred=available.stream().max(Comparator.comparingDouble(g->allianceScore(bot,personality,g))).orElse(null);
        if(preferred==null) return "Wait: no available alliance to join.";
        // Existing members need a clear improvement; stable preferences prevent switching every review.
        if(current!=null && current.members()<=current.capacity() && allianceScore(bot,personality,preferred)<allianceScore(bot,personality,current)+15)
            return "Stay: no clearly better alliance for this personality.";
        if(current!=null) alliances.leave(bot);
        alliances.join(bot,preferred.id());
        return "Joined "+preferred.name()+": preferred size, success and individual affinity.";
    }

    private double allianceScore(long bot,AiPersonality personality,AllianceService.Group group) {
        double fullness=(double)group.members()/group.capacity();
        boolean smaller=Set.of(AiPersonality.EXPANDER,AiPersonality.BUILDER,AiPersonality.MERCHANT).contains(personality);
        double size=30*(smaller?1-fullness:fullness)*personality.cooperation;
        double success=Math.min(20,Math.log1p(group.kills())*2)/personality.caution;
        // Stable per-player affinity, rather than always selecting the first database row.
        return size+success+new SplittableRandom(bot*31+group.id()*17).nextDouble(10);
    }
    /** Policy changes happen on the commander clock, and never expel existing members. */
    private void recruit(AllianceService.Group group) {
        var profiles=jdbc.queryForList("SELECT personality FROM ai_bot WHERE user_id=?",String.class,group.leaderId());
        var personality=profiles.isEmpty()?AiPersonality.BALANCED:AiPersonality.valueOf(profiles.getFirst());
        int minimum=switch(personality) {
            case TACTICIAN -> Math.min(3,alliances.playerLevel(group.leaderId()));
            case VANGUARD,RIDER,ARCHER -> Math.min(2,alliances.playerLevel(group.leaderId()));
            default -> 1;
        };
        boolean inviteOnly=personality==AiPersonality.TACTICIAN || personality==AiPersonality.GUARDIAN;
        alliances.recruitment(group.leaderId(),group.id(),new AllianceService.Recruitment(minimum,inviteOnly));
        int places=Math.max(0,group.capacity()-group.members());
        if(!inviteOnly || places==0) return;
        for(var candidate:jdbc.queryForList("SELECT u.id,u.username FROM game_user u JOIN player_state p ON p.user_id=u.id WHERE u.is_bot AND p.country_id=? AND NOT EXISTS(SELECT 1 FROM alliance_member m WHERE m.user_id=u.id) AND NOT EXISTS(SELECT 1 FROM alliance_invitation i WHERE i.user_id=u.id AND i.alliance_id=?) ORDER BY u.id",group.countryId(),group.id())) {
            long user=((Number)candidate.get("id")).longValue();
            if(alliances.playerLevel(user)<minimum) continue;
            alliances.invite(group.leaderId(),group.id(),candidate.get("username").toString());
            if(--places==0) break;
        }
    }
    private List<Long> bots(long alliance) {
        return jdbc.queryForList("SELECT m.user_id FROM alliance_member m JOIN game_user u ON u.id=m.user_id WHERE m.alliance_id=? AND u.is_bot ORDER BY m.user_id",Long.class,alliance);
    }
    private String plan(AllianceService.Group g) {
        List<CityArmy> force=bots(g.id()).stream().flatMap(u->armies.projectedOwn(u).stream()).filter(a->a.arrivesAt==null).toList();
        if(force.isEmpty())return "Wait: no idle AI armies available.";
        var map=world.world();
        var movements=armies.publicMovements();
        var combat=balances.current().combat().settings();
        // Reinforce publicly threatened friendly cities before expanding against neutrals.
        var threatened=map.cities().stream().filter(c->g.countryId().equals(c.countryId()) && (c.battleActive()
                || movements.stream().anyMatch(a->c.id().equals(a.destinationCityId)&&!g.countryId().equals(a.countryId))))
                .max(Comparator.comparingDouble(WorldService.CityDto::multiplier));
        Set<String> friendlyCities = new HashSet<>();
        map.cities().stream().filter(c -> g.countryId().equals(c.countryId()) && !c.battleActive()).forEach(c -> friendlyCities.add(c.id()));
        Set<String> borderCities = new HashSet<>();
        for (var r : map.routes()) {
            if (friendlyCities.contains(r.from())) borderCities.add(r.to());
            if (friendlyCities.contains(r.to())) borderCities.add(r.from());
        }
        WorldService.CityDto target=threatened.orElseGet(()->map.cities().stream()
                .filter(c->c.countryId()==null&&!c.battleActive()&&borderCities.contains(c.id()))
                .filter(c->force.stream().anyMatch(a->!path(map,a.cityId,c.id(),g.countryId()).isEmpty()))
                .filter(c->{
                    var defenders=armies.visibleAt(c.id());
                    double available=force.stream().filter(a->friendlyCities.contains(a.cityId)&&!path(map,a.cityId,c.id(),g.countryId()).isEmpty())
                            .filter(a->{long count=a.slots.stream().mapToLong(CityArmy.Slot::count).sum();return count>=MIN_SOLDIERS&&a.food>=requiredFood(a,force.size()+defenders.size());})
                            .mapToDouble(a->effective(a,defenders,combat)).sum();
                    return available>=defendingStrength(defenders,defenses.status(c.id()),combat)*1.3;
                })
                .sorted(Comparator.comparingDouble(WorldService.CityDto::multiplier).reversed()
                        .thenComparingDouble(c->armies.visibleAt(c.id()).stream().mapToDouble(a->strength(a,combat)).sum()))
                .findFirst().orElse(null));
        if(target==null)return "Wait: no reachable objective.";
        int maxSeconds=force.stream().mapToInt(a->{var p=path(map,a.cityId,target.id(),g.countryId());return p.isEmpty()?0:(p.size()-1)*(travel(a)+10);}).max().orElse(0);
        int priority=threatened.isPresent()?5:target.multiplier()>=1.5?5:4;
        alliances.issue(g.leaderId(),g.id(),new AllianceService.Request(threatened.isPresent()?"DEFEND":"ATTACK",target.id(),clock.instant().plusSeconds(Math.max(120,maxSeconds+60)),priority));
        return threatened.isPresent()?"Issued a defensive objective.":"Issued a neutral-city attack objective.";
    }
    private record Candidate(CityArmy army,List<String> route,double score) { }
    private void assess(AllianceService.Group g,AllianceService.Order o) {
        jdbc.update("UPDATE alliance_assignment a SET status='FAILED',reason='Army no longer exists.' WHERE a.order_id=? AND a.status IN ('PLANNED','MOVING','ARRIVED') AND NOT EXISTS(SELECT 1 FROM army WHERE id=a.army_id)",o.id());
        var map=world.world();
        List<CityArmy> enemies=armies.visibleAt(o.cityId()).stream().filter(a->!g.countryId().equals(a.countryId)).toList();
        var combat=balances.current().combat().settings();
        double enemy=defendingStrength(enemies,defenses.status(o.cityId()),combat);
        // Visible incoming hostile armies contribute uncertainty; counts are not inferred from private state.
        boolean incoming=armies.publicMovements().stream().anyMatch(a->o.cityId().equals(a.destinationCityId)&&!g.countryId().equals(a.countryId));
        Map<Long,List<Candidate>> chosen=new LinkedHashMap<>();Map<Long,Integer> totals=new HashMap<>();
        for(long bot:bots(g.id())) {
            var own=armies.projectedOwn(bot);totals.put(bot,own.size());
            var profiles=jdbc.queryForList("SELECT personality FROM ai_bot WHERE user_id=?",String.class,bot);
            var personality=profiles.isEmpty()?AiPersonality.BALANCED:AiPersonality.valueOf(profiles.getFirst());
            int quota=Math.min(own.size(),Math.max(1,(int)Math.ceil(own.size()*(.25+.1*o.priority())*personality.cooperation)));
            List<Candidate> eligible=new ArrayList<>();
            for(CityArmy a:own) {
                if(a.arrivesAt!=null || world.city(a.cityId).battleActive())continue;
                if(jdbc.queryForObject("SELECT count(*) FROM alliance_assignment WHERE order_id=? AND army_id=?::uuid",Integer.class,o.id(),a.id)>0)continue;
                if(jdbc.queryForObject("SELECT count(*) FROM alliance_assignment a JOIN alliance_order o ON o.id=a.order_id WHERE a.army_id=?::uuid AND a.status IN ('PLANNED','MOVING','ARRIVED') AND o.status='ACTIVE'",Integer.class,a.id)>0)continue;
                long count=a.slots.stream().mapToLong(CityArmy.Slot::count).sum();
                double attackFood=count*new com.fourbanners.server.battle.BattleEngine.Settings().foodPerSoldier;
                if(count<MIN_SOLDIERS || a.food<requiredFood(a,enemies.size()+1))continue;
                var route=path(map,a.cityId,o.cityId(),g.countryId());
                if(route.isEmpty() || clock.instant().plusSeconds((long)(route.size()-1)*(travel(a)+10)).isAfter(o.kind().equals("ATTACK")?o.arriveAt():o.expiresAt()))continue;
                double readiness=Math.min(1,a.food/(attackFood*10));
                double score=40+o.priority()*10+readiness*20-Math.max(0,route.size()-2)*5
                        +(personality.cooperation-1)*10-(personality.caution-1)*30;
                if(score>=60)eligible.add(new Candidate(a,route,score));
            }
            eligible.sort(Comparator.comparingDouble((Candidate c)->strength(c.army(),combat)).reversed());
            int already=jdbc.queryForObject("SELECT count(*) FROM alliance_assignment WHERE order_id=? AND user_id=? AND status IN ('PLANNED','MOVING','ARRIVED')",Integer.class,o.id(),bot);
            chosen.put(bot,eligible.stream().limit(Math.max(0,quota-already)).toList());
        }
        int participants=enemies.size()+chosen.values().stream().mapToInt(List::size).sum()
                +jdbc.queryForObject("SELECT count(*) FROM alliance_assignment WHERE order_id=? AND status IN ('PLANNED','MOVING','ARRIVED')",Integer.class,o.id());
        chosen.replaceAll((bot,candidates)->candidates.stream().filter(c->c.army().food>=requiredFood(c.army(),participants)).toList());
        double contribution=chosen.values().stream().flatMap(List::stream).mapToDouble(c->effective(c.army(),enemies,combat)).sum();
        // Count existing commitments, so a later review never treats allies already on the road as absent.
        for(long bot:bots(g.id()))for(CityArmy a:armies.projectedOwn(bot))
            if(jdbc.queryForObject("SELECT count(*) FROM alliance_assignment WHERE order_id=? AND army_id=?::uuid AND status IN ('PLANNED','MOVING','ARRIVED')",Integer.class,o.id(),a.id)>0)contribution+=effective(a,enemies,combat);
        boolean safe=!o.kind().equals("ATTACK") || contribution>=enemy*(world.city(o.cityId()).countryId()==null?1.3:1.6)*(incoming?1.25:1);
        if(!safe)jdbc.update("UPDATE alliance_assignment SET status='CANCELLED',reason='Visible defenders now outweigh the coalition.' WHERE order_id=? AND status='PLANNED'",o.id());
        for(var entry:chosen.entrySet()) {
            long bot=entry.getKey();
            if(safe)for(Candidate c:entry.getValue())jdbc.update("INSERT INTO alliance_assignment(order_id,user_id,army_id,route) VALUES (?,?,?::uuid,?::jsonb) ON CONFLICT DO NOTHING",o.id(),bot,c.army().id,json(c.route()));
            int committed=jdbc.queryForObject("SELECT count(*) FROM alliance_assignment WHERE order_id=? AND user_id=? AND status IN ('PLANNED','MOVING','ARRIVED')",Integer.class,o.id(),bot);
            String status=committed==0?"DECLINED":committed<totals.get(bot)?"PARTIAL":"ACCEPTED";
            String reason=!safe?"Visible defenders outweigh the coalition; continue training and production.":committed==0?"No idle army with 500 soldiers, sufficient food (10 rounds; 15 for large battles) and a reachable deadline.":status.equals("PARTIAL")?"Contribute ready armies; retain reserves or unavailable armies.":"Ready armies committed to the shared objective.";
            double score=entry.getValue().stream().mapToDouble(Candidate::score).average().orElse(0);
            jdbc.update("INSERT INTO alliance_response(order_id,user_id,status,reason,committed,available,score) VALUES (?,?,?,?,?,?,?) ON CONFLICT(order_id,user_id) DO UPDATE SET status=EXCLUDED.status,reason=EXCLUDED.reason,committed=EXCLUDED.committed,available=EXCLUDED.available,score=EXCLUDED.score",o.id(),bot,status,reason,committed,totals.get(bot),score);
        }
    }
    private void execute(AllianceService.Group g,AllianceService.Order o) {
        var map=world.world();
        for(var row:jdbc.queryForList("SELECT * FROM alliance_assignment WHERE order_id=? AND status IN ('PLANNED','MOVING') ORDER BY id",o.id())) {
            long id=((Number)row.get("id")).longValue(), user=((Number)row.get("user_id")).longValue();String armyId=row.get("army_id").toString();
            if(!Objects.equals(alliances.membership(user),g.id()) || !Boolean.TRUE.equals(jdbc.queryForObject("SELECT is_bot FROM game_user WHERE id=?",Boolean.class,user))) {assignment(id,"CANCELLED","Not an AI alliance member.");continue;}
            var a=armies.projectedOwn(user).stream().filter(v->v.id.equals(armyId)).findFirst().orElse(null);
            if(a==null){assignment(id,"FAILED","Army no longer exists.");continue;}
            if(a.arrivesAt!=null)continue;
            if(a.cityId.equals(o.cityId())){assignment(id,"ARRIVED","Reached objective; combat remains server-controlled.");continue;}
            long count=a.slots.stream().mapToLong(CityArmy.Slot::count).sum();
            if(count<MIN_SOLDIERS || a.food<requiredFood(a,armies.visibleAt(o.cityId()).size()+jdbc.queryForObject("SELECT count(*) FROM alliance_assignment WHERE order_id=? AND status IN ('PLANNED','MOVING','ARRIVED')",Integer.class,o.id()))){assignment(id,"FAILED","Army no longer meets soldier or food requirements.");continue;}
            if(world.city(a.cityId).battleActive()){assignment(id,"FAILED","Army entered combat; no retreat or forced movement.");continue;}
            var route=path(map,a.cityId,o.cityId(),g.countryId());
            if(route.size()<2){assignment(id,"FAILED","No route through friendly cities.");continue;}
            Instant departure=o.kind().equals("ATTACK") && route.size()==2?o.arriveAt().minusSeconds(travel(a)):clock.instant();
            if(departure.isAfter(clock.instant())) {assignment(id,"PLANNED","Waiting at staging city for the coordinated departure.");continue;}
            if(departure.isBefore(clock.instant().minusSeconds(3)) || clock.instant().plusSeconds((long)(route.size()-1)*travel(a)).isAfter(o.kind().equals("ATTACK")?o.arriveAt().plusSeconds(3):o.expiresAt())) {assignment(id,"FAILED","Cannot meet the shared arrival deadline.");continue;}
            String next=route.get(1);
            try {
                nested.executeWithoutResult(tx->armies.dispatchAt(user,armyId,next,departure));
                assignment(id,"MOVING",route.size()==2?"Final leg scheduled for the shared arrival time.":"Moving through friendly territory to the staging city.");
            } catch(ApiException ex) {assignment(id,"FAILED",ex.getMessage());}
        }
    }
    private void assignment(long id,String status,String reason){jdbc.update("UPDATE alliance_assignment SET status=?,reason=? WHERE id=?",status,reason,id);}
    private void end(AllianceService.Order o,String status,String reason) {
        jdbc.update("UPDATE alliance_order SET status=?,reason=? WHERE id=?",status,reason,o.id());
        jdbc.update("UPDATE alliance_assignment SET status='CANCELLED',reason=? WHERE order_id=? AND status IN ('PLANNED','MOVING')",reason,o.id());
    }
    private int travel(CityArmy a){return balances.current().rules().travelSecondsPerRoute().get(a.type);}
    /** Shortest route; only the final city may be hostile. */
    private List<String> path(WorldService.WorldDto map,String from,String to,String country) {
        Set<String> friendly=new HashSet<>();map.cities().stream().filter(c->country.equals(c.countryId())&&!c.battleActive()).forEach(c->friendly.add(c.id()));
        Map<String,String> previous=new HashMap<>();ArrayDeque<String> q=new ArrayDeque<>();q.add(from);previous.put(from,null);
        while(!q.isEmpty()) {
            String current=q.remove();if(current.equals(to))break;
            for(var r:map.routes()) {
                String next=r.from().equals(current)?r.to():r.to().equals(current)?r.from():null;
                if(next!=null&&!previous.containsKey(next)&&(next.equals(to)||friendly.contains(next))){previous.put(next,current);q.add(next);}
            }
        }
        if(!previous.containsKey(to))return List.of();
        List<String> route=new ArrayList<>();for(String p=to;p!=null;p=previous.get(p))route.add(p);Collections.reverse(route);return route;
    }
    static double strength(CityArmy a,com.fourbanners.server.battle.BattleEngine.Settings combat) {
        return a.slots.stream().mapToDouble(s->s.count()*Math.sqrt(combat.tierAttack[s.tier()-1]*combat.tierHp[s.tier()-1])*Math.max(.2,a.attack/combat.attackBaseline)).sum();
    }
    static double defendingStrength(List<CityArmy> armies,CityDefenseService.Status defense,com.fourbanners.server.battle.BattleEngine.Settings combat) {
        return armies.stream().mapToDouble(a->strength(a,combat)).sum()
                *Math.sqrt((1+defense.attackPercent()/100.0)*(1+defense.defensePercent()/100.0));
    }
    static double effective(CityArmy a,List<CityArmy> enemies,com.fourbanners.server.battle.BattleEngine.Settings combat) {
        String dominant=enemies.stream().max(Comparator.comparingDouble(v->strength(v,combat))).map(v->v.type).orElse("");
        boolean counter=(a.type.equals("INFANTRY")&&dominant.equals("ARCHER"))||(a.type.equals("ARCHER")&&dominant.equals("CAVALRY"))||(a.type.equals("CAVALRY")&&dominant.equals("INFANTRY"));
        return strength(a,combat)*(counter?1+combat.counterBonus:1);
    }
    private String json(Object value){try{return mapper.writeValueAsString(value);}catch(Exception e){throw new IllegalStateException(e);}}
}
