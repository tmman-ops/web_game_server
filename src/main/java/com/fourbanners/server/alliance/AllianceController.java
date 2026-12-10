package com.fourbanners.server.alliance;

import java.util.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import com.fourbanners.server.auth.GamePrincipal;

@RestController
@RequestMapping("/api/alliances")
public class AllianceController {
    private final AllianceService service;
    public AllianceController(AllianceService service) {this.service=service;}
    public record Name(String name) { }
    public record Successor(long userId) { }
    @GetMapping public Map<String,Object> list(@AuthenticationPrincipal GamePrincipal p) {
        Map<String,Object> result=new HashMap<>();result.put("alliances",service.list(p.userId()));result.put("membership",service.membership(p.userId()));return result;
    }
    @GetMapping("/{id}") public AllianceService.Detail detail(@AuthenticationPrincipal GamePrincipal p,@PathVariable long id) {return service.detail(p.userId(),id);}
    @PostMapping public AllianceService.Group create(@AuthenticationPrincipal GamePrincipal p,@RequestBody Name name) {return service.create(p.userId(),name.name());}
    @PostMapping("/{id}/join") public Map<String,String> join(@AuthenticationPrincipal GamePrincipal p,@PathVariable long id) {service.join(p.userId(),id);return Map.of("status","JOINED");}
    @PostMapping("/leave") public Map<String,String> leave(@AuthenticationPrincipal GamePrincipal p) {service.leave(p.userId());return Map.of("status","LEFT");}
    @PostMapping("/{id}/leader") public Map<String,String> transfer(@AuthenticationPrincipal GamePrincipal p,@PathVariable long id,@RequestBody Successor successor) {service.transfer(p.userId(),id,successor.userId());return Map.of("status","TRANSFERRED");}
    @PostMapping("/{id}/orders") public AllianceService.Order issue(@AuthenticationPrincipal GamePrincipal p,@PathVariable long id,@RequestBody AllianceService.Request body) {return service.issue(p.userId(),id,body);}
    @PostMapping("/{id}/cancel") public Map<String,String> cancel(@AuthenticationPrincipal GamePrincipal p,@PathVariable long id) {service.cancel(p.userId(),id);return Map.of("status","CANCELLED");}
}
