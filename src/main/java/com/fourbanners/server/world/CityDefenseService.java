package com.fourbanners.server.world;

import java.time.Clock;
import java.time.Instant;
import java.sql.Timestamp;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fourbanners.server.api.ApiException;
import com.fourbanners.server.balance.BalanceService;
import com.fourbanners.server.economy.PlayerStateStore;
import com.fourbanners.server.economy.Production;

/** City-funded defenses share the army command lock with capture and battle admission. */
@Service
public class CityDefenseService {
    public record Status(int level, long donations, long nextThreshold, int attackPercent, int defensePercent,
                         Instant garrisonReadyAt, boolean battleActive, String countryId) { }
    private final JdbcTemplate jdbc;
    private final WorldService world;
    private final BalanceService balances;
    private final PlayerStateStore players;
    private final ObjectMapper mapper;
    private final Clock clock;

    public CityDefenseService(JdbcTemplate jdbc, WorldService world, BalanceService balances,
                              PlayerStateStore players, ObjectMapper mapper, Clock clock) {
        this.jdbc=jdbc;this.world=world;this.balances=balances;this.players=players;this.mapper=mapper;this.clock=clock;
    }
    public Status status(String cityId) {
        var rows=jdbc.query("SELECT country_id,defense_donations,garrison_ready_at,EXISTS(SELECT 1 FROM battle WHERE city_id=city.id AND status='RUNNING') AS active FROM city WHERE id=?",
                (r,i)-> {
                    long amount=r.getString("country_id")==null?0:r.getLong("defense_donations");
                    int level=amount>=200000?3:amount>=50000?2:1;
                    var ready=r.getTimestamp("garrison_ready_at");
                    return new Status(level,amount,level==3?200000:level==2?200000:50000,level*5,level==3?20:level*5,
                            ready==null?null:ready.toInstant(),r.getBoolean("active"),r.getString("country_id"));
                },cityId);
        if(rows.isEmpty())throw ApiException.notFound("CITY_NOT_FOUND","City not found.");
        return rows.getFirst();
    }
    @Transactional
    public Status donate(long userId,String cityId,long amount) {
        var balance=balances.current();
        jdbc.queryForObject("SELECT pg_advisory_xact_lock(1178752084)::text",String.class);
        var city=status(cityId);
        var player=players.lockAndLoad(userId);
        if(player==null || !player.countryId().equals(city.countryId()))
            throw ApiException.conflict("FRIENDLY_CITY_REQUIRED","Donate only to a friendly city.");
        if(city.battleActive())throw ApiException.conflict("CITY_IN_BATTLE","Donations are disabled during battle.");
        if(amount<=0 || amount>200000-city.donations())
            throw ApiException.badRequest("INVALID_DONATION","Choose a positive amount within the remaining city funding limit.");
        Production.settle(player.state(),balance,world.multipliers(),clock.instant());
        if(player.state().money<amount)throw ApiException.conflict("INSUFFICIENT_MONEY","Not enough money.");
        player.state().money-=amount;players.save(userId,player.state());
        jdbc.update("UPDATE city SET defense_donations=defense_donations+? WHERE id=?",amount,cityId);
        var next=status(cityId);
        if(next.level()>city.level()) {
            // During recovery, upgrades must not bypass the post-battle cooldown.
            if(next.garrisonReadyAt()==null || !next.garrisonReadyAt().isAfter(clock.instant())) {
                jdbc.update("DELETE FROM city_garrison WHERE city_id=?",cityId);
                garrison(cityId);
            }
        }
        return status(cityId);
    }
    /** Caller holds the command lock. No regeneration, even overdue, while a battle is running. */
    public List<CityArmy> garrison(String cityId) {
        return garrison(cityId, true);
    }
    public List<CityArmy> projectedGarrison(String cityId) {
        return garrison(cityId, false);
    }
    private List<CityArmy> garrison(String cityId, boolean persist) {
        var s=status(cityId);
        if(s.countryId()==null || s.level()==1)return List.of();
        var saved=jdbc.queryForList("SELECT armies::text FROM city_garrison WHERE city_id=?",String.class,cityId);
        boolean recovered=s.garrisonReadyAt()!=null&&!clock.instant().isBefore(s.garrisonReadyAt());
        if(!s.battleActive() && (recovered || (saved.isEmpty()&&s.garrisonReadyAt()==null))) {
            var force=generate(cityId,s);
            if (!persist) return force;
            try {jdbc.update("INSERT INTO city_garrison(city_id,armies) VALUES (?,?::jsonb) ON CONFLICT(city_id) DO UPDATE SET armies=EXCLUDED.armies",cityId,mapper.writeValueAsString(force));}
            catch(Exception e){throw new IllegalStateException(e);}
            jdbc.update("UPDATE city SET garrison_ready_at=NULL WHERE id=?",cityId);
            return force;
        }
        if(saved.isEmpty())return List.of();
        try{return mapper.readValue(saved.getFirst(),new TypeReference<List<CityArmy>>(){});}
        catch(Exception e){throw new IllegalStateException(e);}
    }
    public void battleEnded(String cityId,boolean captured) {
        if(captured) {
            jdbc.update("UPDATE city SET defense_donations=0,garrison_ready_at=NULL WHERE id=?",cityId);
            jdbc.update("DELETE FROM city_garrison WHERE city_id=?",cityId);
        } else if(status(cityId).level()>1) {
            jdbc.update("UPDATE city SET garrison_ready_at=? WHERE id=?",Timestamp.from(clock.instant().plusSeconds(1800)),cityId);
        }
    }
    private List<CityArmy> generate(String cityId,Status s) {
        var color=world.world().countries().stream().filter(c->c.id().equals(s.countryId())).findFirst().orElseThrow().color();
        var result=new ArrayList<CityArmy>();
        for(int i=0;i<(s.level()==3?11:10);i++) {
            boolean elite=i==10;
            var a=new CityArmy();a.id=cityId+"-defense-"+i;a.cityId=cityId;a.countryId=s.countryId();a.color=color;
            a.name="City guard "+(i+1);a.nameZh=(elite?"城防精銳":"城防守軍")+"·"+(i+1);
            a.type=List.of("INFANTRY","ARCHER","CAVALRY").get(i%3);a.classification=elite?"ELITE":"NORMAL";
            a.x=4+(i%5)*3;a.y=5+(i/5)*4;a.attack=a.speed=elite?80:50;
            int count=elite?2000:s.level()==3?1000:500;
            a.leadership=count/20;a.slots=CityArmy.distribute(elite?3:s.level()==3?2:1,count);a.food=count*20;
            result.add(a);
        }
        return result;
    }
}
