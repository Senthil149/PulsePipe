package com.pulsepipe.service;

import com.pulsepipe.audit.AuditService;
import com.pulsepipe.dto.AuthDtos;
import com.pulsepipe.entity.User;
import com.pulsepipe.exception.ApiException;
import com.pulsepipe.repository.UserRepository;
import com.pulsepipe.security.JwtService;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.Map;
import java.util.Optional;

@Service
public class AuthService {
    /** Compared when the user does not exist so response timing does not reveal valid usernames. */
    private final String dummyHash;
    private final UserRepository users;
    private final PasswordEncoder encoder;
    private final JwtService jwt;
    private final AuditService audit;

    public AuthService(UserRepository users, PasswordEncoder encoder, JwtService jwt, AuditService audit) {
        this.users = users;
        this.encoder = encoder;
        this.jwt = jwt;
        this.audit = audit;
        this.dummyHash = encoder.encode(java.util.UUID.randomUUID().toString());
    }

    @Transactional(noRollbackFor = ApiException.class) // keep the LOGIN_FAILED audit record
    public AuthDtos.LoginResponse login(AuthDtos.LoginRequest request) {
        Optional<User> user = users.findByUsername(request.username());
        boolean matches = encoder.matches(request.password(), user.map(User::getPasswordHash).orElse(dummyHash));
        if (user.isEmpty() || !matches || !user.get().isEnabled()) {
            audit.record(request.username(), "LOGIN_FAILED", "User", null, Map.of());
            throw new ApiException(HttpStatus.UNAUTHORIZED, "INVALID_CREDENTIALS", "Invalid username or password");
        }
        User u = user.get();
        u.setLastLoginAt(Instant.now());
        audit.record(u.getUsername(), "LOGIN", "User", u.getId(), Map.of());
        JwtService.IssuedToken token = jwt.issue(u.getUsername(), u.getRole().name());
        return new AuthDtos.LoginResponse(token.token(), token.expiresAt(), u.getUsername(), u.getRole().name());
    }
}
