package com.autograder.appapi;

import com.autograder.identity.User;
import com.autograder.identity.UserRepository;
import com.autograder.shared.UserRole;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Locale;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;

/**
 * Creates the platform owner's account from configuration at API startup, and resets its password when the configured
 * one changed. Lives in app-api so the worker, which also scans the identity module, never touches it.
 */
@Component
class PlatformAdminBootstrap implements ApplicationRunner {

    private final UserRepository users;
    private final PasswordEncoder passwordEncoder;
    private final String email;
    private final String password;

    PlatformAdminBootstrap(UserRepository users, PasswordEncoder passwordEncoder,
                           @Value("${platform.admin.email:}") String email,
                           @Value("${platform.admin.password:}") String password) {
        this.users = users;
        this.passwordEncoder = passwordEncoder;
        this.email = email.trim().toLowerCase(Locale.ROOT);
        this.password = password;
    }

    @Override
    public void run(ApplicationArguments args) {
        if (email.isEmpty() && password.isEmpty()) {
            return;
        }
        // Messages name the setting, never its value: the password must not reach the logs.
        if (email.isEmpty() || password.isEmpty()) {
            throw new IllegalStateException("Set both PLATFORM_ADMIN_EMAIL and PLATFORM_ADMIN_PASSWORD, or neither");
        }
        if (!email.matches("[^@\\s]+@[^@\\s]+\\.[^@\\s]+")) {
            throw new IllegalStateException("PLATFORM_ADMIN_EMAIL is not a valid email address");
        }
        int bytes = password.getBytes(StandardCharsets.UTF_8).length;
        if (bytes < 8 || bytes > 72) { // the API's password rule; BCrypt cannot hash more than 72 bytes
            throw new IllegalStateException("PLATFORM_ADMIN_PASSWORD must be 8 to 72 bytes long");
        }
        users.findByOrganizationIdIsNullAndEmail(email).ifPresentOrElse(owner -> {
            if (!passwordEncoder.matches(password, owner.getPasswordHash())) {
                owner.setPasswordHash(passwordEncoder.encode(password));
                users.save(owner);
            }
        }, () -> users.save(new User(UUID.randomUUID(), null, email, passwordEncoder.encode(password),
                "Platform owner", UserRole.PLATFORM_ADMIN, Instant.now())));
    }
}
