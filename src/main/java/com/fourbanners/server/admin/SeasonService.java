package com.fourbanners.server.admin;

import java.time.Clock;
import java.time.Duration;
import java.sql.Timestamp;
import java.util.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fourbanners.server.api.ApiException;
import com.fourbanners.server.economy.*;
import com.fourbanners.server.world.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class SeasonService {
    public record Settings(long revision,int circles,int triangles,int squares,int spacing,int durationDays) {}
    public record Status(String id,String endsAt,boolean ended,Settings settings) {}
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final WorldService world;
    private final EconomyService economy;
    private final PlayerStateStore players;
    private final PublicController rankings;
    private final ObjectMapper mapper;
    private final Clock clock;
    public SeasonService(JdbcTemplate jdbc,TransactionTemplate tx,WorldService world,EconomyService economy,
                         PlayerStateStore players,PublicController rankings,ObjectMapper mapper,Clock clock) {
        this.jdbc=jdbc;this.tx=tx;this.world=world;this.economy=economy;this.players=players;this.rankings=rankings;this.mapper=mapper;this.clock=clock;
    }
    public Status status() {
        var settings=jdbc.queryForObject("SELECT * FROM season_settings WHERE id=1",(r,i)->new Settings(r.getLong("revision"),r.getInt("circles"),r.getInt("triangles"),r.getInt("squares"),r.getInt("spacing"),r.getInt("duration_days")));
        return jdbc.queryForObject("SELECT season_id,ends_at FROM world_meta WHERE id=1",(r,i)->new Status(r.getString(1),r.getTimestamp(2).toInstant().toString(),!clock.instant().isBefore(r.getTimestamp(2).toInstant()),settings));
    }
    public Status configure(long actor,Settings s) {
        if(s.circles()<32||s.triangles()<4||s.squares()<4||s.circles()>400||s.triangles()>200||s.squares()>100
                ||s.circles()%4!=0||s.triangles()%4!=0||s.squares()%4!=0||s.spacing()<40||s.spacing()>160||s.durationDays()<1||s.durationDays()>365)
            throw ApiException.badRequest("INVALID_MAP","Use city counts divisible by four, at least 32 circles, 4 triangles and 4 squares; spacing 40–160; duration 1–365 days.");
        try {WorldGenerator.configured(1,s.circles(),s.triangles(),s.squares(),s.spacing());}
        catch(IllegalArgumentException e){throw ApiException.badRequest("INVALID_MAP",e.getMessage());}
        return tx.execute(t->{
            if(jdbc.update("UPDATE season_settings SET revision=revision+1,circles=?,triangles=?,squares=?,spacing=?,duration_days=? WHERE id=1 AND revision=?",s.circles(),s.triangles(),s.squares(),s.spacing(),s.durationDays(),s.revision())!=1)
                throw ApiException.conflict("STALE_REVISION","Reload season settings before saving.");
            return status();
        });
    }
    public Status restart(long actor,String confirmation) {
        tx.executeWithoutResult(t->{
            jdbc.queryForList("SELECT id FROM world_meta WHERE id=1 FOR UPDATE");
            var current=status();
            if(!current.ended())throw ApiException.conflict("SEASON_NOT_ENDED","The season has not ended.");
            if(!current.id().equals(confirmation))throw ApiException.badRequest("CONFIRM_SEASON","Type the current season ID to confirm.");
            if(jdbc.queryForObject("SELECT count(*) FROM battle WHERE status='RUNNING'",Integer.class)>0)
                throw ApiException.conflict("BATTLES_RUNNING","Wait for active battles to finish before restarting.");
            jdbc.update("INSERT INTO season_archive(id,ended_at,rankings) VALUES (?, ?, ?::jsonb)",current.id(),Timestamp.from(clock.instant()),json(rankings.rankings()));
            jdbc.update("INSERT INTO archived_battle_report SELECT ?,battle_id,user_id,city_id,created_at,read_at,report FROM battle_report",current.id());
            var botCountries=new HashMap<Long,String>();
            jdbc.query("SELECT u.id,p.country_id FROM game_user u LEFT JOIN player_state p ON p.user_id=u.id WHERE u.is_bot",r->{botCountries.put(r.getLong(1),r.getString(2));});
            for(String table:List.of("battle_report","alliance","ai_decision","army","battle","city_garrison","player_state","route","city","season_enrollment","country_relation"))jdbc.update("DELETE FROM "+table);
            var s=current.settings();long seed=new java.security.SecureRandom().nextLong();
            var map=WorldGenerator.configured(seed,s.circles(),s.triangles(),s.squares(),s.spacing());
            int index=0;
            for(var c:map.cities())jdbc.update("INSERT INTO city(id,name,name_zh,x,y,country_id,multiplier,initial,neutral_soldiers,sort_order) VALUES (?,?,?,?,?,?,?,?,?,?)",c.id(),c.name(),c.nameZh(),c.x(),c.y(),c.countryId(),c.multiplier(),c.initial(),c.neutralSoldiers(),index++);
            for(var r:map.routes())jdbc.update("INSERT INTO route VALUES (?,?)",r.from(),r.to());
            var now=clock.instant();String next="season-"+UUID.randomUUID().toString().substring(0,20);
            jdbc.update("UPDATE world_meta SET seed=?,season_id=?,season_name=?,starts_at=?,ends_at=?,status='ACTIVE',map_revision=4 WHERE id=1",seed,next,"Four Banners",Timestamp.from(now),Timestamp.from(now.plus(Duration.ofDays(s.durationDays()))));
            jdbc.update("INSERT INTO season_enrollment SELECT id FROM game_user WHERE NOT is_bot");
            var bots=jdbc.queryForList("SELECT id FROM game_user WHERE is_bot ORDER BY id",Long.class);
            for(int i=0;i<bots.size();i++) {
                String previous=botCountries.get(bots.get(i));
                String country=previous==null?map.countries().get(i%4).id():previous;
                String home=map.cities().stream().filter(c->country.equals(c.countryId())).toList().get(i/4%4).id();
                players.insert(bots.get(i),country,home,economy.newPlayerState(home));
            }
            jdbc.update("UPDATE ai_bot SET next_decision_at=?,next_alliance_at=?,next_land_index=0,last_alliance_reason=NULL",Timestamp.from(now.plusSeconds(60)),Timestamp.from(now.plusSeconds(60)));
            jdbc.update("INSERT INTO admin_edit_audit(actor,subject,before_value,after_value) VALUES (?, 'season-reset',?::jsonb,?::jsonb)",actor,json(current.id()),json(next));
        });
        world.load();
        economy.clearRouteCache();
        return status();
    }
    public boolean needsCountry(long user){return jdbc.queryForObject("SELECT count(*) FROM season_enrollment WHERE user_id=?",Integer.class,user)>0;}
    public void join(long user,String country) {
        tx.executeWithoutResult(t->{
            if(jdbc.queryForList("SELECT user_id FROM season_enrollment WHERE user_id=? FOR UPDATE",user).isEmpty())throw ApiException.conflict("ALREADY_JOINED","Already joined this season.");
            var cities=jdbc.queryForList("SELECT id FROM city WHERE country_id=? ORDER BY initial DESC,sort_order",String.class,country);
            if(cities.isEmpty())throw ApiException.badRequest("INVALID_COUNTRY","Choose a surviving country.");
            String home=cities.get(0);players.insert(user,country,home,economy.newPlayerState(home));
            jdbc.update("DELETE FROM season_enrollment WHERE user_id=?",user);
        });
    }
    private String json(Object value){try{return mapper.writeValueAsString(value);}catch(Exception e){throw new IllegalStateException(e);}}
}
