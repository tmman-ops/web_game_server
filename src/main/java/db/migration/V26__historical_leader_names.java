package db.migration;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fourbanners.server.economy.HistoricalLeaderNames;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.HashMap;
import java.util.Map;

/** Rename existing A/B leaders once, preserving IDs, stats and historical reports. */
public class V26__historical_leader_names extends BaseJavaMigration {
    @Override
    public void migrate(Context context) throws Exception {
        var connection = context.getConnection();
        var mapper = new ObjectMapper();
        Map<String, JsonNode> leaders = new HashMap<>();
        try (var query = connection.createStatement();
             var rows = query.executeQuery("SELECT user_id, state::text FROM player_state");
             var update = connection.prepareStatement("UPDATE player_state SET state=?::jsonb WHERE user_id=?")) {
            while (rows.next()) {
                var state = (ObjectNode) mapper.readTree(rows.getString(2));
                boolean changed = false;
                for (var leader : state.path("leaders")) {
                    leaders.put(rows.getLong(1) + ":" + leader.path("id").asText(), leader);
                    if (!HistoricalLeaderNames.applies(leader.path("rarity").asText())) continue;
                    var name = HistoricalLeaderNames.NAMES.get(Math.floorMod(
                            leader.path("id").asText().hashCode(), HistoricalLeaderNames.NAMES.size()));
                    ((ObjectNode) leader).put("name", name.english()).put("nameZh", name.chinese());
                    changed = true;
                }
                if (changed) {
                    update.setString(1, mapper.writeValueAsString(state));
                    update.setLong(2, rows.getLong(1));
                    update.executeUpdate();
                }
            }
        }
        try (var statement = connection.createStatement()) {
            statement.executeUpdate("""
                    UPDATE army a SET state = a.state || jsonb_build_object(
                        'name', l->>'name', 'nameZh', l->>'nameZh', 'leaderRarity', l->>'rarity')
                    FROM player_state p, LATERAL jsonb_array_elements(p.state->'leaders') l
                    WHERE a.user_id = p.user_id AND a.leader_id = l->>'id'
                    """);
        }
        // A resumed battle writes its snapshots back to army.state. Keep every frame's metadata
        // consistent so it cannot restore old names or lose rarity after the migration.
        try (var query = connection.createStatement();
             var rows = query.executeQuery("SELECT id, checkpoint::text FROM battle WHERE status='RUNNING' AND checkpoint IS NOT NULL");
             var update = connection.prepareStatement("UPDATE battle SET checkpoint=?::jsonb WHERE id=?")) {
            while (rows.next()) {
                var checkpoint = mapper.readTree(rows.getString(2));
                renameArmies(checkpoint, leaders);
                update.setString(1, mapper.writeValueAsString(checkpoint));
                update.setLong(2, rows.getLong(1));
                update.executeUpdate();
            }
        }
    }

    private void renameArmies(JsonNode node, Map<String, JsonNode> leaders) {
        if (node instanceof ObjectNode object) {
            var leader = leaders.get(node.path("ownerId").asText() + ":" + node.path("leaderId").asText());
            if (leader != null) {
                object.set("name", leader.get("name"));
                object.set("nameZh", leader.get("nameZh"));
                object.set("leaderRarity", leader.get("rarity"));
            }
        }
        if (node.isContainerNode()) node.forEach(child -> renameArmies(child, leaders));
    }
}
