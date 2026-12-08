package com.pulsepipe.security;

import com.pulsepipe.config.PulsePipeProperties;
import com.pulsepipe.entity.Role;
import com.pulsepipe.entity.User;
import com.pulsepipe.repository.UserRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.annotation.Order;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.security.SecureRandom;
import java.util.Base64;

/**
 * Creates bootstrap accounts only when they do not exist. Never overwrites existing users.
 * Passwords come from environment variables; if the admin password is missing a random one is
 * generated and printed once, the same approach Spring Boot uses for its default user.
 */
@Component
@Order(0)
public class BootstrapUsersInitializer implements ApplicationRunner {
    private static final Logger log = LoggerFactory.getLogger(BootstrapUsersInitializer.class);
    private final UserRepository users;
    private final PasswordEncoder encoder;
    private final PulsePipeProperties props;

    public BootstrapUsersInitializer(UserRepository users, PasswordEncoder encoder, PulsePipeProperties props) {
        this.users = users;
        this.encoder = encoder;
        this.props = props;
    }

    @Override
    @Transactional
    public void run(ApplicationArguments args) {
        String adminPassword = props.security().bootstrapAdminPassword();
        if (users.findByUsername("admin").isEmpty()) {
            boolean generated = adminPassword == null || adminPassword.isBlank();
            if (generated) {
                byte[] bytes = new byte[12];
                new SecureRandom().nextBytes(bytes);
                adminPassword = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
            }
            users.save(new User("admin", encoder.encode(adminPassword), Role.ADMIN));
            if (generated) {
                log.warn("Created bootstrap user 'admin' with generated password: {}  (set PULSEPIPE_ADMIN_PASSWORD to control it)", adminPassword);
            } else {
                log.info("Created bootstrap user 'admin'");
            }
        }
        createIfConfigured("operator", props.security().bootstrapOperatorPassword(), Role.OPERATOR);
        createIfConfigured("viewer", props.security().bootstrapViewerPassword(), Role.VIEWER);
    }

    private void createIfConfigured(String username, String password, Role role) {
        if (password != null && !password.isBlank() && users.findByUsername(username).isEmpty()) {
            users.save(new User(username, encoder.encode(password), role));
            log.info("Created bootstrap user '{}'", username);
        }
    }
}
