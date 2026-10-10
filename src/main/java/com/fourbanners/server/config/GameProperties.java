package com.fourbanners.server.config;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties("game")
public record GameProperties(
        String uiPath,
        String balancePath,
        String worldSeed,
        @DefaultValue("14d") Duration authenticatedSessionTimeout,
        @DefaultValue Auth auth) {

    public record Auth(
            @DefaultValue("30") int loginAttemptsPerIp,
            @DefaultValue("5m") Duration loginIpWindow,
            @DefaultValue("10") int loginFailuresPerUsername,
            @DefaultValue("15m") Duration loginUsernameWindow,
            @DefaultValue("10") int registrationsPerIp,
            @DefaultValue("300") int registrationsGlobal,
            @DefaultValue("1h") Duration registrationWindow,
            @DefaultValue("50000") int maxTrackedKeys) {
    }
}
