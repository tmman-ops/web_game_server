package com.fourbanners.server.admin;

import com.fourbanners.server.auth.GamePrincipal;
import com.fourbanners.server.api.ApiException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import org.springframework.http.HttpStatus;
import java.util.*;

@RestController
public class SeasonController {
    private final SeasonService seasons;private final AdminAccess access;private final JdbcTemplate jdbc;private final ObjectMapper mapper;
    public SeasonController(SeasonService seasons,AdminAccess access,JdbcTemplate jdbc,ObjectMapper mapper){this.seasons=seasons;this.access=access;this.jdbc=jdbc;this.mapper=mapper;}
    private void require(GamePrincipal p){if(p==null||!access.isAdmin(p.userId()))throw new ApiException(HttpStatus.FORBIDDEN,"FORBIDDEN","Admin access required.");}
    @GetMapping("/api/admin/season") public SeasonService.Status status(@AuthenticationPrincipal GamePrincipal p){require(p);return seasons.status();}
    @PostMapping("/api/admin/season/settings") public SeasonService.Status settings(@AuthenticationPrincipal GamePrincipal p,@RequestBody SeasonService.Settings s){require(p);return seasons.configure(p.userId(),s);}
    public record Confirmation(String confirmation){}
    @PostMapping("/api/admin/season/restart") public SeasonService.Status restart(@AuthenticationPrincipal GamePrincipal p,@RequestBody Confirmation c){require(p);return seasons.restart(p.userId(),c.confirmation());}
    @GetMapping("/api/season/enrollment") public Map<String,Boolean> enrollment(@AuthenticationPrincipal GamePrincipal p){return Map.of("needsCountry",seasons.needsCountry(p.userId()));}
    public record Country(String countryId){}
    @PostMapping("/api/season/join") public Map<String,Boolean> join(@AuthenticationPrincipal GamePrincipal p,@RequestBody Country c){seasons.join(p.userId(),c.countryId());return Map.of("ok",true);}
    @GetMapping("/api/seasons") public List<Map<String,Object>> archives(){return jdbc.query("SELECT id,ended_at,rankings::text FROM season_archive ORDER BY ended_at DESC",(r,i)->{try{return Map.of("id",r.getString(1),"endedAt",r.getTimestamp(2).toInstant().toString(),"rankings",mapper.readTree(r.getString(3)));}catch(Exception e){throw new IllegalStateException(e);}});}
}
