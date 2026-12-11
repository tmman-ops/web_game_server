package com.fourbanners.server.admin;

import com.fourbanners.server.economy.*;
import com.fourbanners.server.world.CityArmyService;
import com.fourbanners.server.balance.BalanceService;
import com.fourbanners.server.api.ApiException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.util.*;
import java.time.Clock;

@Service
public class PlayerEditor {
    public record LandStock(String id,String cityId,List<PlayerState.SoldierStack> soldiers) { }
    public record Edit(String version,String username,double money,long kills,List<LandStock> lands,List<PlayerState.Leader> leaders) { }
    private final PlayerStateStore players;
    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final CityArmyService armies;
    private final BalanceService balances;
    private final Clock clock;
    public PlayerEditor(PlayerStateStore players,JdbcTemplate jdbc,ObjectMapper mapper,CityArmyService armies,BalanceService balances,Clock clock) {
        this.players=players;this.jdbc=jdbc;this.mapper=mapper;this.armies=armies;this.balances=balances;this.clock=clock;
    }
    @Transactional
    public Edit get(long id) {
        var p=players.lockAndLoad(id);
        if(p==null)throw ApiException.notFound("PLAYER_NOT_FOUND","Player not found.");
        return edit(p);
    }
    private Edit edit(PlayerStateStore.Locked p) {
        var s=p.state();
        String version=jdbc.queryForObject("SELECT updated_at::text FROM player_state WHERE user_id=?",String.class,p.userId());
        return new Edit(version,p.username(),s.money,s.kills,s.lands.stream().map(l->new LandStock(l.id,l.cityId,l.soldiers)).toList(),s.leaders);
    }
    @Transactional
    public Edit save(long actor,long id,Edit edit) {
        balances.current();armies.lockCommands();
        var p=players.lockAndLoad(id);
        if(p==null)throw ApiException.notFound("PLAYER_NOT_FOUND","Player not found.");
        var before=edit(p);
        if(!Objects.equals(before.version(),edit.version()))throw ApiException.conflict("STALE_REVISION","Player changed. Reload before saving.");
        if(edit.username()==null||edit.username().isBlank()||edit.username().length()>24||!Double.isFinite(edit.money())||edit.money()<0||edit.money()>1e12||edit.kills()<0||edit.kills()>1e12||edit.lands()==null||edit.leaders()==null||edit.leaders().size()>balances.current().maxLeaders())
            throw invalid();
        if(!edit.username().equals(p.username()) && jdbc.queryForObject("SELECT count(*) FROM game_user WHERE lower(username)=lower(?) AND id<>?",Integer.class,edit.username(),id)>0)
            throw ApiException.conflict("USERNAME_TAKEN","Name already exists.");
        if(jdbc.queryForObject("SELECT count(*) FROM army a JOIN battle b ON b.city_id=a.city_id WHERE a.user_id=? AND b.status='RUNNING'",Integer.class,id)>0)
            throw ApiException.conflict("CITY_IN_BATTLE","Wait until this player's battles end before editing.");
        var state=p.state();
        var landIds=new HashSet<String>();
        for(var stock:edit.lands()) {
            var land=state.lands.stream().filter(l->l.id.equals(stock.id())).findFirst().orElseThrow(PlayerEditor::invalid);
            if(!landIds.add(stock.id())||stock.soldiers()==null||stock.soldiers().size()>12)throw invalid();
            var types=new HashSet<String>();
            for(var s:stock.soldiers())if(UnitType.parse(s.type)==null||s.tier<1||s.tier>4||s.count<0||s.count>1_000_000_000||!types.add(s.type+":"+s.tier))throw invalid();
            land.soldiers=new ArrayList<>(stock.soldiers());
        }
        if(landIds.size()!=state.lands.size())throw invalid();
        var leaderIds=new HashSet<String>();
        for(var l:edit.leaders()) {
            if(l.id==null||l.id.isBlank()) {l.id=UUID.randomUUID().toString();l.recruitedAt=clock.instant();}
            else if(state.leaders.stream().noneMatch(old->old.id.equals(l.id)))throw invalid();
            if(!leaderIds.add(l.id)||l.name==null||l.name.isBlank()||l.name.length()>64||l.nameZh==null||l.nameZh.isBlank()||l.nameZh.length()>64
                ||!List.of("S","A","B","C","D","E").contains(l.rarity)||l.kills<0||l.kills>1e12
                ||l.attack<1||l.attack>100000||l.speed<1||l.speed>100000||l.leadership<1||l.leadership>100000
                ||!growth(l.attackGrowth)||!growth(l.speedGrowth)||!growth(l.leadershipGrowth))throw invalid();
            l.level=Progression.level(l.kills,Progression.LEADER_BASE);
        }
        var deployed=armies.projectedOwn(id);
        for(var a:deployed) {
            var l=edit.leaders().stream().filter(v->v.id.equals(a.leaderId)).findFirst().orElseThrow(()->ApiException.conflict("LEADER_DEPLOYED","Disband armies before removing their leaders."));
            if(a.slots.stream().mapToLong(s->s.count()).sum()>l.leadership*20L)throw ApiException.conflict("OVER_CAPACITY","Leadership cannot be reduced below the deployed army's capacity.");
        }
        state.leaders=new ArrayList<>(edit.leaders());state.money=edit.money();state.kills=edit.kills();state.level=Progression.level(state.kills,Progression.PLAYER_BASE);
        jdbc.update("UPDATE game_user SET username=? WHERE id=?",edit.username(),id);
        players.save(id,state);
        for(var a:deployed){armies.refreshLeader(a);armies.saveArmy(a);}
        jdbc.update("INSERT INTO admin_edit_audit(actor,subject,before_value,after_value) VALUES (?,?,?::jsonb,?::jsonb)",actor,"player:"+id,json(before),json(edit));
        return get(id);
    }
    private boolean growth(double n){return Double.isFinite(n)&&n>=0&&n<=100;}
    private static ApiException invalid(){return ApiException.badRequest("INVALID_PLAYER_EDIT","Check the player, soldier and leader values.");}
    private String json(Object value){try{return mapper.writeValueAsString(value);}catch(Exception e){throw new IllegalStateException(e);}}
}
