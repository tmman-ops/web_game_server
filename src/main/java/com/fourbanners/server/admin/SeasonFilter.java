package com.fourbanners.server.admin;

import jakarta.servlet.*;
import jakarta.servlet.http.*;
import java.io.IOException;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

@Component
@Order(-200)
public class SeasonFilter extends OncePerRequestFilter {
    private final SeasonGate gate;
    public SeasonFilter(SeasonGate gate) { this.gate=gate; }
    @Override protected void doFilterInternal(HttpServletRequest request,HttpServletResponse response,FilterChain chain)
            throws ServletException,IOException {
        var lock="POST".equals(request.getMethod()) && "/api/admin/season/restart".equals(request.getServletPath())
                ? gate.lock.writeLock() : gate.lock.readLock();
        lock.lock();
        try { chain.doFilter(request,response); } finally { lock.unlock(); }
    }
}
