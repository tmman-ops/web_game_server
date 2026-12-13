package com.fourbanners.server.alliance;

import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.*;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import com.fourbanners.server.ai.AllianceAiService;
import com.fourbanners.server.auth.GamePrincipal;

@RestController
@RequestMapping("/api/alliances")
public class AllianceController {
    private final AllianceService service;
    private final AllianceAiService allianceAi;
    private final boolean aiSchedulerEnabled;
    public AllianceController(AllianceService service, AllianceAiService allianceAi,
                              @Value("${game.ai.scheduler-enabled:true}") boolean aiSchedulerEnabled) {
        this.service=service;
        this.allianceAi=allianceAi;
        this.aiSchedulerEnabled=aiSchedulerEnabled;
    }
    public record Name(String name) { }
    public record Successor(long userId) { }
    public record Invite(String username) { }
    @GetMapping public Map<String,Object> list(@AuthenticationPrincipal GamePrincipal p) {
        Map<String,Object> result=new HashMap<>();result.put("alliances",service.list(p.userId()));result.put("membership",service.membership(p.userId()));result.put("invitations",service.invitations(p.userId()));return result;
    }
    @GetMapping("/{id}") public AllianceService.Detail detail(@AuthenticationPrincipal GamePrincipal p,@PathVariable long id) {return service.detail(p.userId(),id);}
    @PostMapping public AllianceService.Group create(@AuthenticationPrincipal GamePrincipal p,@RequestBody Name name) {return service.create(p.userId(),name.name());}
    @PostMapping("/{id}/join") public Map<String,String> join(@AuthenticationPrincipal GamePrincipal p,@PathVariable long id) {service.join(p.userId(),id);return Map.of("status","JOINED");}
    @PostMapping("/{id}/recruitment") public Map<String,String> recruitment(@AuthenticationPrincipal GamePrincipal p,@PathVariable long id,@RequestBody AllianceService.Recruitment body) {service.recruitment(p.userId(),id,body);return Map.of("status","UPDATED");}
    @PostMapping("/{id}/invite") public Map<String,String> invite(@AuthenticationPrincipal GamePrincipal p,@PathVariable long id,@RequestBody Invite body) {service.invite(p.userId(),id,body.username());return Map.of("status","INVITED");}
    @PostMapping("/{id}/kick") public Map<String,String> kick(@AuthenticationPrincipal GamePrincipal p,@PathVariable long id,@RequestBody Successor body) {service.kick(p.userId(),id,body.userId());return Map.of("status","REMOVED");}
    @PostMapping("/{id}/decline") public Map<String,String> decline(@AuthenticationPrincipal GamePrincipal p,@PathVariable long id) {service.decline(p.userId(),id);return Map.of("status","DECLINED");}
    @PostMapping("/leave") public Map<String,String> leave(@AuthenticationPrincipal GamePrincipal p) {service.leave(p.userId());return Map.of("status","LEFT");}
    @PostMapping("/{id}/leader") public Map<String,String> transfer(@AuthenticationPrincipal GamePrincipal p,@PathVariable long id,@RequestBody Successor successor) {service.transfer(p.userId(),id,successor.userId());return Map.of("status","TRANSFERRED");}
    @PostMapping("/{id}/orders") public AllianceService.Order issue(@AuthenticationPrincipal GamePrincipal p,@PathVariable long id,@RequestBody AllianceService.Request body) {
        var order = service.issue(p.userId(),id,body);
        if (aiSchedulerEnabled) allianceAi.processAllianceOrders(id);
        return order;
    }
    @PostMapping("/{id}/cancel") public Map<String,String> cancel(@AuthenticationPrincipal GamePrincipal p,@PathVariable long id) {service.cancel(p.userId(),id);return Map.of("status","CANCELLED");}
    @PostMapping("/{id}/orders/{orderId}/cancel") public Map<String,String> cancelOrder(@AuthenticationPrincipal GamePrincipal p,@PathVariable long id,@PathVariable long orderId) {service.cancelOrder(p.userId(),id,orderId);return Map.of("status","CANCELLED");}
}
