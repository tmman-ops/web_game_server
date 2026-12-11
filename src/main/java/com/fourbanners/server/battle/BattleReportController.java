package com.fourbanners.server.battle;

import java.util.*;
import com.fasterxml.jackson.databind.*;
import com.fourbanners.server.auth.GamePrincipal;
import com.fourbanners.server.api.ApiException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

/** Private, durable inbox. Report contents are immutable; only read state changes. */
@RestController
@RequestMapping("/api/reports")
public class BattleReportController {
    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    public BattleReportController(JdbcTemplate jdbc,ObjectMapper mapper){this.jdbc=jdbc;this.mapper=mapper;}
    @GetMapping public List<JsonNode> list(@AuthenticationPrincipal GamePrincipal p,@RequestParam(defaultValue="0") long before) {
        return jdbc.query("SELECT report::text,read_at FROM (SELECT battle_id,user_id,report,read_at FROM battle_report UNION ALL SELECT battle_id,user_id,report,read_at FROM archived_battle_report) reports WHERE user_id=? AND (?=0 OR battle_id<?) ORDER BY battle_id DESC LIMIT 50",
                (r,i)->{var node=(com.fasterxml.jackson.databind.node.ObjectNode)read(r.getString(1));node.put("read",r.getTimestamp(2)!=null);return node;},p.userId(),before,before);
    }
    @PostMapping("/{id}/read") public Map<String,String> mark(@AuthenticationPrincipal GamePrincipal p,@PathVariable long id) {
        if(jdbc.update("UPDATE battle_report SET read_at=coalesce(read_at,now()) WHERE battle_id=? AND user_id=?",id,p.userId())==0
                &&jdbc.update("UPDATE archived_battle_report SET read_at=coalesce(read_at,now()) WHERE battle_id=? AND user_id=?",id,p.userId())==0)
            throw ApiException.notFound("REPORT_NOT_FOUND","Report not found.");
        return Map.of("status","READ");
    }
    private JsonNode read(String json){try{return mapper.readTree(json);}catch(Exception e){throw new IllegalStateException(e);}}
}
