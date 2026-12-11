package com.fourbanners.server;

import static org.assertj.core.api.Assertions.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fourbanners.server.support.*;
import com.fourbanners.server.economy.*;
import com.fourbanners.server.world.*;
import java.util.*;

class ManagementTest extends IntegrationTestBase {
    @Autowired ObjectMapper mapper;
    @Autowired PlayerStateStore states;
    @Autowired CityArmyService armies;

    @Test void adminEditsAreAuthorizedVersionedAndPreserveUneditedData() throws Exception {
        var user=player("edit");long id=user.get("/api/me").body().at("/player/id").asLong();
        assertThat(user.get("/api/admin/players/"+id).status()).isEqualTo(403);
        var admin=player("editor");long actor=admin.get("/api/me").body().at("/player/id").asLong();
        jdbc.update("UPDATE game_user SET is_admin=true WHERE id=?",actor);
        String path="/api/admin/players/"+id;
        var edit=(ObjectNode)admin.get(path).body();
        var original=states.load(id);edit.put("money",12345).put("kills",2501);
        var leader=edit.withArray("leaders").addObject();leader.put("id","").put("name","Test hero").put("nameZh","測試名將").put("rarity","S").put("attack",99).put("speed",87).put("leadership",101).put("attackGrowth",2.1).put("speedGrowth",1.3).put("leadershipGrowth",2.8).put("kills",300);
        var stack=((ObjectNode)edit.withArray("lands").get(0)).withArray("soldiers").addObject();stack.put("type","CAVALRY").put("tier",3).put("count",123);
        var saved=admin.post(path,edit);assertThat(saved.status()).as(saved.body().toString()).isEqualTo(200);
        var after=states.load(id);assertThat(after.money).isEqualTo(12345);assertThat(after.kills).isEqualTo(2501);
        assertThat(after.leaders.getFirst().level).isEqualTo(3);assertThat(after.lands.getFirst().soldiers.getFirst().count).isEqualTo(123);
        assertThat(after.lands.getFirst().buildings).usingRecursiveComparison().isEqualTo(original.lands.getFirst().buildings);
        assertThat(admin.post(path,edit).code()).isEqualTo("STALE_REVISION");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM admin_edit_audit WHERE subject=?",Integer.class,"player:"+id)).isEqualTo(1);
        assertThat(user.post("/api/leaders/"+after.leaders.getFirst().id+"/dismiss",Map.of()).status()).isEqualTo(200);
        assertThat(user.post("/api/lands/"+after.lands.getFirst().id+"/abandon",Map.of()).code()).isEqualTo("LAND_IN_USE");
        var empty=states.load(id);empty.lands.getFirst().soldiers.clear();states.save(id,empty);
        assertThat(user.post("/api/lands/"+empty.lands.getFirst().id+"/abandon",Map.of()).status()).isEqualTo(200);
        assertThat(states.load(id).lands).isEmpty();
    }

    @Test void templatesAreStaticEditableAndCoverEveryHighTier() {
        var admin=player("heroes");long id=admin.get("/api/me").body().at("/player/id").asLong();
        jdbc.update("UPDATE game_user SET is_admin=true WHERE id=?",id);
        var list=admin.get("/api/admin/heroes").body();assertThat(list.size()).isEqualTo(150);
        var tiers=new HashSet<String>();list.forEach(n->tiers.add(n.at("/hero/rarity").asText()));assertThat(tiers).containsExactlyInAnyOrder("S","A","B");
        var edit=(ObjectNode)list.get(0).deepCopy();((ObjectNode)edit.get("hero")).put("attack",91);
        var saved=admin.post("/api/admin/heroes",edit);assertThat(saved.status()).isEqualTo(200);
        assertThat(saved.body().at("/hero/attack").asInt()).isEqualTo(91);
        assertThat(admin.post("/api/admin/heroes",edit).code()).isEqualTo("STALE_REVISION");
    }

    @Test void foodTransferConservesFoodAndRejectsForeignMovingAndBattleArmies() throws Exception {
        var client=player("food");var me=client.get("/api/me").body();long id=me.at("/player/id").asLong();String city=me.at("/lands/0/cityId").asText();
        var state=states.load(id);var leader=new PlayerState.Leader();leader.id=UUID.randomUUID().toString();leader.name="Food";leader.nameZh="糧軍";leader.rarity="B";leader.leadership=100;state.leaders.add(leader);states.save(id,state);
        CityArmy a=new CityArmy();a.id=UUID.randomUUID().toString();a.ownerId=""+id;a.leaderId=leader.id;a.cityId=city;a.countryId=me.at("/player/countryId").asText();a.type="INFANTRY";a.name="One";a.food=37.5;a.slots=List.of(new CityArmy.Slot(1,12));
        CityArmy b=mapper.readValue(mapper.writeValueAsString(a),CityArmy.class);b.id=UUID.randomUUID().toString();b.leaderId="other";b.food=0;b.foodDepleted=true;
        for(var army:List.of(a,b))jdbc.update("INSERT INTO army(id,user_id,leader_id,city_id,state) VALUES (?::uuid,?,?,?,?::jsonb)",army.id,id,army.leaderId,city,mapper.writeValueAsString(army));
        String path="/api/armies/"+a.id+"/transfer-food";var body=Map.of("targetId",b.id,"amount",12.25);
        assertThat(player("foreign").post(path,body).status()).isEqualTo(404);
        assertThat(client.post(path,body).status()).isEqualTo(200);
        var result=armies.projectedOwn(id);assertThat(result.stream().mapToDouble(v->v.food).sum()).isEqualTo(37.5);
        assertThat(result.stream().filter(v->v.id.equals(b.id)).findFirst().orElseThrow().foodDepleted).isFalse();
        assertThat(client.post(path,Map.of("targetId",b.id,"amount",26)).code()).isEqualTo("INSUFFICIENT_FOOD");
        assertThat(client.post("/api/leaders/"+a.leaderId+"/dismiss",Map.of()).code()).isEqualTo("LEADER_DEPLOYED");
        jdbc.update("INSERT INTO battle(city_id,status) VALUES (?,'RUNNING')",city);
        try {assertThat(client.post(path,body).code()).isEqualTo("ARMY_IN_BATTLE");}
        finally {jdbc.update("DELETE FROM battle WHERE city_id=? AND status='RUNNING'",city);}
        a.arrivesAt=clock.instant().plusSeconds(60);a.targetX=1;a.targetY=0;armies.saveArmy(a);
        assertThat(client.post(path,body).code()).isEqualTo("ARMY_MOVING");
        jdbc.update("DELETE FROM army WHERE user_id=?",id);
    }
}
