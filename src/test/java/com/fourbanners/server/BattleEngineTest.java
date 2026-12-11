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
    @Test void completedRoundResultsAreFrozenAndExcludePendingReinforcements() {
        var state=BattleEngine.create(List.of(army("a","attack",9,1,1000),army("d","defend",10,1,500)),settings());
        state=BattleEngine.step(state).state();
        assertThat(state.completedRounds).isEmpty();
        state.pending.add(army("late","attack",10,1,700)); // Enemy occupies the cell; cannot enter yet.
        state.log.clear(); // Simulator requests omit the presentation log.
        state=BattleEngine.step(state).state();
        var result=state.completedRounds.getFirst();
        assertThat(result.round()).isEqualTo(1);
        assertThat(result.countries()).containsExactly(
                new BattleEngine.CountryRound("attack",1000,960,40,100),
                new BattleEngine.CountryRound("defend",500,400,100,40));
        state=BattleEngine.step(state).state();
        assertThat(state.completedRounds).containsExactly(result);
        var ending=BattleEngine.step(BattleEngine.create(List.of(army("a","attack",9,1,1000),army("d","defend",10,1,10)),settings())).state();
        assertThat(ending.outcome).isNotNull();
        assertThat(ending.completedRounds.getFirst().countries()).contains(new BattleEngine.CountryRound("defend",10,0,10,0));
    }
    @Test void cityBonusesApplyOnlyToDefendersIncludingNewReinforcements() {
        long[] attackingKills={95,90,83}, defendingKills={105,110,115};
        for(int level=1;level<=3;level++) {
            var config=settings();config.cityDefenseLevel=level;
            var attack=army("a","attack",9,1,1000);
            var defend=army("d","defend",10,1,1000);
            var state=BattleEngine.create(List.of(attack,defend),config);
            var result=BattleEngine.step(state);
            assertThat(result.state().log.stream().filter(e->"ATTACK".equals(e.get("kind"))).findFirst().orElseThrow().get("kills")).isEqualTo(attackingKills[level-1]);
            // Fresh defending reinforcement acts first; it receives the same bonus as original defenders.
            defend.speed=100;state=BattleEngine.create(List.of(attack),config);state.pending.add(defend);
            result=BattleEngine.step(state);
            assertThat(result.state().log.stream().filter(e->"ATTACK".equals(e.get("kind"))).findFirst().orElseThrow().get("kills")).isEqualTo(defendingKills[level-1]);
        }
    }
    @Test void everyTierUsesDoubledHealth() {
        long[] expectedKills={100,71,52,40}; // 1,000 tier-1 soldiers deal 4,000 damage.
        for(int tier=1;tier<=4;tier++) {
            var result=BattleEngine.step(BattleEngine.create(List.of(army("a","attack",9,1,1000),army("d","defend",10,tier,1000)),settings()));
            assertThat(result.state().log.stream().filter(e->"ATTACK".equals(e.get("kind"))).findFirst().orElseThrow().get("kills")).isEqualTo(expectedKills[tier-1]);
        }
    }
    @Test void reducedFoodCostPaysAllFiveSlotsAtExactFractionalBudget() {
        for (double budget : new double[] {.05, .049}) {
            var a=army("a","attack",9,1,1,1,1,1,1);a.food=budget;
            var result=BattleEngine.step(BattleEngine.create(List.of(a,army("d","defend",10,1,1000)),settings()));
            assertThat(result.frames().stream().filter(f->"ATTACK".equals(f.event().get("kind"))).count())
                    .isEqualTo(budget==.05?5:4);
            assertThat(result.state().armies.getFirst().food).isCloseTo(budget==.05?0:.009,within(1e-9));
        }
        var a=army("a","attack",9,1,100,100,100,100,100);a.food=5;
        var result=BattleEngine.step(BattleEngine.create(List.of(a,army("d","defend",10,1,1000)),settings()));
        assertThat(result.state().armies.getFirst().food).isZero();
        assertThat(result.frames().stream().filter(f->"ATTACK".equals(f.event().get("kind"))).count()).isEqualTo(5);
    }
    @Test void movementRangeAndSpeedOrderingUseTheAuthoritativeEngine() {
        for(var type:List.of("INFANTRY","CAVALRY","ARCHER")) {
            var a=army("a","attack",0,1,100);a.type=type;
            var d=army("d","defend",19,1,1000);
            var result=BattleEngine.step(BattleEngine.create(List.of(a,d),settings()));
            assertThat(result.state().armies.getFirst().x).isEqualTo(type.equals("CAVALRY")?6:3);
        }
        var a=army("a","attack",10,1,100);a.type="ARCHER";
        var d=army("d","defend",12,1,1000);
        var result=BattleEngine.step(BattleEngine.create(List.of(a,d),settings()));
        assertThat(result.frames()).noneMatch(f->"MOVE".equals(f.event().get("kind")));
        assertThat(result.state().armies.getLast().slots.getFirst().count()).isEqualTo(990);
        a.type="INFANTRY";a.y=9;d.x=11;
        result=BattleEngine.step(BattleEngine.create(List.of(a,d),settings()));
        var move=result.frames().stream().filter(f->"MOVE".equals(f.event().get("kind"))).findFirst().orElseThrow();
        assertThat((List<?>)move.event().get("path")).hasSize(2);
        var one=army("a","attack",0,1,1);var two=army("b","attack",0,1,1);two.speed=one.speed;
        d.x=19;d.y=19;
        var state=BattleEngine.create(List.of(two,d,one),settings());
        for(int i=0;i<3;i++)state=BattleEngine.step(state).state();
        assertThat(state.log.stream().filter(e->"TURN_START".equals(e.get("kind"))).map(e->e.get("armyId"))).containsExactly("a","b","d");
    }
    @Test void countersAndTierHpApplyToActualKills() {
        for(var pair:List.of(List.of("INFANTRY","ARCHER"),List.of("ARCHER","CAVALRY"),List.of("CAVALRY","INFANTRY"))) {
            var a=army("a","attack",9,3,100);a.attack=60;a.type=pair.getFirst();
            var d=army("d","defend",10,4,1000);d.type=pair.getLast();
            var state=BattleEngine.step(BattleEngine.create(List.of(a,d),settings())).state();
            assertThat(state.armies.getLast().slots.getFirst().count()).isEqualTo(984); // floor(100×9×1.2×1.5/100)=16
            a.type=pair.getLast();d.type=pair.getFirst();
            state=BattleEngine.step(BattleEngine.create(List.of(a,d),settings())).state();
            assertThat(state.armies.getLast().slots.getFirst().count()).isEqualTo(990);
        }
    }
    @Test void unaffordableSlotDoesNotPreventCheaperSlotOrCauseRetaliation() {
        var a=army("a","attack",9,1,100,20);a.food=45;
        var d=army("d","defend",10,1,1000);var cfg=settings();cfg.foodPerSoldier=2;
        var result=BattleEngine.step(BattleEngine.create(List.of(a,d),cfg));
        assertThat(result.state().log.stream().filter(e->"ATTACK".equals(e.get("kind"))).map(e->e.get("slotIndex"))).containsExactly(1);
        assertThat(result.state().armies.getFirst().food).isEqualTo(5);
        assertThat(BattleEngine.total(result.state().armies.getFirst())).isEqualTo(120);
        assertThat(BattleEngine.total(result.state().armies.getLast())).isEqualTo(998);
    }
    @Test void blockedReinforcementWaitsAndFoodlessArmyCanStillBeKilled() {
        var a=army("a","attack",0,1,10);a.food=0;
        var d=army("d","defend",1,1,1000);
        var s=BattleEngine.create(List.of(a,d),settings());s.pending.add(army("blocked","attack",1,1,10));
        s=BattleEngine.step(s).state();assertThat(s.pending).hasSize(1);
        s=BattleEngine.step(s).state();
        assertThat(s.outcome.winner()).isEqualTo("DEFENDER");
        assertThat(s.armies).extracting(v->v.id).containsExactly("d");
        assertThat(s.pending).hasSize(1);
    }
    @Test void attackingTierAndSlotCountsDetermineDamageWithoutSpill() {
        var a=army("a","attack",9,1,1,50,100,200,300);
        var d=army("d","defend",10,1,8,1000);
        var before=BattleEngine.create(List.of(d,a),settings());
        var result=BattleEngine.step(before);
        var attacks=result.state().log.stream().filter(e->e.get("kind").equals("ATTACK")).toList();
        assertThat(attacks).extracting(e->e.get("kills")).containsExactly(0L,5L,3L,20L,30L);
        assertThat(attacks).extracting(e->e.get("slotIndex")).containsExactly(0,1,2,3,4);
        assertThat(attacks).extracting(e->e.get("targetSlotIndex")).containsExactly(0,0,0,1,1);
        assertThat(result.state().armies.stream().filter(v->v.id.equals("d")).findFirst().orElseThrow().slots)
                .containsExactly(new CityArmy.Slot(1,0),new CityArmy.Slot(1,950));
        assertThat(result.state().armies.stream().filter(v->v.id.equals("a")).findFirst().orElseThrow().food).isCloseTo(999993.49,within(.000001));
        assertThat(before.armies.getFirst().slots.getFirst().count()).isEqualTo(8);
        a.slots=List.of(new CityArmy.Slot(4,100));
        var tier4=BattleEngine.step(BattleEngine.create(List.of(a,army("d","defend",10,1,1000)),settings()));
        assertThat(tier4.state().log.stream().filter(e->e.get("kind").equals("ATTACK")).findFirst().orElseThrow().get("kills")).isEqualTo(32L);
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
