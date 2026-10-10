package com.fourbanners.server.auth;

import java.io.Serial;
import java.io.Serializable;
import java.security.Principal;

/** Authenticated account stored in the (JDBC-persisted) session's security context. */
public record GamePrincipal(long userId, String username) implements Principal, Serializable {

    @Serial
    private static final long serialVersionUID = 1L;

    @Override
    public String getName() {
        return username;
    }
}
