package com.fourbanners.server.admin;

import java.util.List;
import java.util.Map;
import com.fourbanners.server.auth.GamePrincipal;
import com.fourbanners.server.economy.HeroCatalog;
import com.fourbanners.server.api.ApiException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

@RestController
public class ManagementController {
    private final AdminAccess access;
    private final PlayerEditor players;
    private final HeroCatalog heroes;
    private final JdbcTemplate jdbc;
    public ManagementController(AdminAccess access,PlayerEditor players,HeroCatalog heroes,JdbcTemplate jdbc){this.access=access;this.players=players;this.heroes=heroes;this.jdbc=jdbc;}
    private void require(GamePrincipal p){if(p==null||!access.isAdmin(p.userId()))throw new ApiException(HttpStatus.FORBIDDEN,"FORBIDDEN","Admin access required.");}
    @GetMapping("/api/admin/players")
    List<Map<String,Object>> players(@AuthenticationPrincipal GamePrincipal p){require(p);return jdbc.queryForList("SELECT u.id,u.username,u.is_bot FROM game_user u JOIN player_state s ON s.user_id=u.id ORDER BY u.id");}
    @GetMapping("/api/admin/players/{id}")
    PlayerEditor.Edit player(@AuthenticationPrincipal GamePrincipal p,@PathVariable long id){require(p);return players.get(id);}
    @PostMapping("/api/admin/players/{id}")
    PlayerEditor.Edit save(@AuthenticationPrincipal GamePrincipal p,@PathVariable long id,@RequestBody PlayerEditor.Edit edit){require(p);return players.save(p.userId(),id,edit);}
    @GetMapping("/api/admin/heroes")
    List<HeroCatalog.Entry> heroes(@AuthenticationPrincipal GamePrincipal p){require(p);return heroes.all();}
    @PostMapping("/api/admin/heroes")
    HeroCatalog.Entry hero(@AuthenticationPrincipal GamePrincipal p,@RequestBody HeroCatalog.Entry edit){require(p);return heroes.update(p.userId(),edit);}
}
