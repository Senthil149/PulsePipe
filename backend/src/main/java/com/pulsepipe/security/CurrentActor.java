package com.pulsepipe.security;

import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.Optional;

public final class CurrentActor {
    private CurrentActor() {
    }

    public static Optional<AuthPrincipal> principal() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && auth.getPrincipal() instanceof AuthPrincipal p) {
            return Optional.of(p);
        }
        return Optional.empty();
    }

    /** Name used in audit records: the user, "apikey:<prefix>", or "system". */
    public static String name() {
        return principal().map(p -> p.isApiKey() ? "apikey:" + p.name() : p.name()).orElse("system");
    }
}
