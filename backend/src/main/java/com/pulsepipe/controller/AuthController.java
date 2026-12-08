package com.pulsepipe.controller;

import com.pulsepipe.dto.AuthDtos;
import com.pulsepipe.security.AuthPrincipal;
import com.pulsepipe.security.CurrentActor;
import com.pulsepipe.service.AuthService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirements;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/auth")
@Tag(name = "Authentication")
public class AuthController {
    private final AuthService auth;

    public AuthController(AuthService auth) {
        this.auth = auth;
    }

    @PostMapping("/login")
    @SecurityRequirements
    @Operation(summary = "Exchange username/password for a JWT (rate limited per client IP)")
    public AuthDtos.LoginResponse login(@Valid @RequestBody AuthDtos.LoginRequest request) {
        return auth.login(request);
    }

    @GetMapping("/me")
    @Operation(summary = "Current caller identity and role")
    public AuthDtos.MeResponse me() {
        AuthPrincipal p = CurrentActor.principal().orElseThrow();
        return new AuthDtos.MeResponse(p.name(), p.role(), p.kind().name());
    }
}
