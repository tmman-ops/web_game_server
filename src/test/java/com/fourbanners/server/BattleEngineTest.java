package com.fourbanners.server;

import com.fourbanners.server.battle.BattleEngine;
import com.fourbanners.server.world.CityArmy;
import org.junit.jupiter.api.Test;
import java.util.*;
import static org.assertj.core.api.Assertions.*;

class BattleEngineTest {
    static CityArmy army(String id, String country, int x, int tier, long... counts) {
        var a=new CityArmy(); a.id=id; a.name=id; a.countryId=country; a.type="INFANTRY";
        a.x=x; a.y=10; a.attack=50; a.speed=country.equals("attack")?90:40; a.food=1_000_000;
        for(long count:counts) a.slots.add(new CityArmy.Slot(tier,count));
        return a;
    }
    static BattleEngine.Settings settings() { var s=new BattleEngine.Settings();s.defenderCountryId="defend";return s; }
    @Test void attackingTierAndSlotCountsDetermineDamageWithoutSpill() {
        var a=army("a","attack",9,1,1,50,100,200,300);
        var d=army("d","defend",10,1,8,1000);
        var before=BattleEngine.create(List.of(d,a),settings());
        var result=BattleEngine.step(before);
        var attacks=result.state().log.stream().filter(e->e.get("kind").equals("ATTACK")).toList();
        assertThat(attacks).extracting(e->e.get("kills")).containsExactly(0L,8L,20L,40L,60L);
        assertThat(result.state().armies.stream().filter(v->v.id.equals("d")).findFirst().orElseThrow().slots)
                .containsExactly(new CityArmy.Slot(1,880));
        assertThat(result.state().armies.stream().filter(v->v.id.equals("a")).findFirst().orElseThrow().food).isEqualTo(999349);
        assertThat(before.armies.getFirst().slots.getFirst().count()).isEqualTo(8);
        a.slots=List.of(new CityArmy.Slot(4,100));
        var tier4=BattleEngine.step(BattleEngine.create(List.of(a,army("d","defend",10,1,1000)),settings()));
        assertThat(tier4.state().log.stream().filter(e->e.get("kind").equals("ATTACK")).findFirst().orElseThrow().get("kills")).isEqualTo(65L);
    }
    @Test void foodlessBattleEndsOnceWithDefenderVictoryAtRound100() {
        var a=army("a","attack",9,1,10); var d=army("d","defend",10,1,10);
        a.food=d.food=0;
        var s=BattleEngine.create(List.of(a,d),settings());
        for(int i=0;i<201 && s.outcome==null;i++) s=BattleEngine.step(s).state();
        assertThat(s.outcome).isEqualTo(new BattleEngine.Outcome("DEFENDER","ROUND_LIMIT",100));
        assertThat(s.log.stream().filter(e->e.get("kind").equals("ATTACK"))).isEmpty();
        assertThat(s.log.stream().filter(e->e.get("kind").equals("BATTLE_END"))).hasSize(1);
        assertThat(BattleEngine.step(s).frames()).isEmpty();
    }
    @Test void reinforcementsJoinNextRoundAndThirdCountryIsRejected() {
        var s=BattleEngine.step(BattleEngine.create(List.of(army("a","attack",0,1,10),army("d","defend",19,1,10)),settings())).state();
        s.pending.add(army("r","attack",0,1,10));
        s=BattleEngine.step(s).state(); assertThat(s.pending).hasSize(1);
        s=BattleEngine.step(s).state(); assertThat(s.pending).isEmpty(); assertThat(s.round).isEqualTo(2);
        assertThat(s.armies).extracting(a->a.id).contains("r");
        assertThatThrownBy(()->BattleEngine.create(List.of(army("a","attack",0,1,10),army("x","third",5,1,10)),settings()))
                .hasMessageContaining("Only the defending");
    }
}
