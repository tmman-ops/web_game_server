package db.migration;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fourbanners.server.economy.HistoricalLeaderNames;
import org.flywaydb.core.api.migration.*;
import java.util.*;

/** Existing S leaders keep their identity and abilities; only names change. */
public class V29__s_hero_names extends BaseJavaMigration {
    public void migrate(Context context) throws Exception {
        var db=context.getConnection();var mapper=new ObjectMapper();var renamed=new HashMap<String,JsonNode>();
        try(var q=db.createStatement();var rows=q.executeQuery("SELECT user_id,state::text FROM player_state");
            var update=db.prepareStatement("UPDATE player_state SET state=?::jsonb WHERE user_id=?")) {
            while(rows.next()) {
                var state=mapper.readTree(rows.getString(2));boolean changed=false;
                for(var leader:state.path("leaders"))if("S".equals(leader.path("rarity").asText())) {
                    var name=HistoricalLeaderNames.NAMES.get(Math.floorMod(leader.path("id").asText().hashCode(),HistoricalLeaderNames.NAMES.size()));
                    ((ObjectNode)leader).put("name",name.english()).put("nameZh",name.chinese());
                    renamed.put(rows.getLong(1)+":"+leader.path("id").asText(),leader);changed=true;
                }
                if(changed){update.setString(1,mapper.writeValueAsString(state));update.setLong(2,rows.getLong(1));update.executeUpdate();}
            }
        }
        try(var q=db.createStatement()) {q.executeUpdate("UPDATE army a SET state=a.state||jsonb_build_object('name',l->>'name','nameZh',l->>'nameZh','leaderRarity',l->>'rarity') FROM player_state p,LATERAL jsonb_array_elements(p.state->'leaders') l WHERE a.user_id=p.user_id AND a.leader_id=l->>'id' AND l->>'rarity'='S'");}
        try(var q=db.createStatement();var rows=q.executeQuery("SELECT id,checkpoint::text FROM battle WHERE status='RUNNING' AND checkpoint IS NOT NULL");
            var update=db.prepareStatement("UPDATE battle SET checkpoint=?::jsonb WHERE id=?")) {
            while(rows.next()){var node=mapper.readTree(rows.getString(2));rename(node,renamed);update.setString(1,mapper.writeValueAsString(node));update.setLong(2,rows.getLong(1));update.executeUpdate();}
        }
    }
    private void rename(JsonNode node,Map<String,JsonNode> names) {
        var leader=names.get(node.path("ownerId").asText()+":"+node.path("leaderId").asText());
        if(node instanceof ObjectNode object&&leader!=null){object.set("name",leader.get("name"));object.set("nameZh",leader.get("nameZh"));object.put("leaderRarity","S");}
        if(node.isContainerNode())node.forEach(child->rename(child,names));
    }
}
