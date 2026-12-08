package com.pulsepipe.security;

/**
 * Authenticated caller. {@code kind} distinguishes dashboard users (JWT) from external producers (API key).
 */
public record AuthPrincipal(String name, String role, String tenantId, Kind kind) {
    public enum Kind { USER, API_KEY }

    public static final String DEFAULT_TENANT = "default";

    public boolean isApiKey() {
        return kind == Kind.API_KEY;
    }

    @Override
    public String toString() {
        return name;
    }
}
