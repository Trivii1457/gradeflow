package com.autograder.appapi;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;

/** Bad owner settings stop the API at startup, without echoing the configured values. */
class PlatformAdminBootstrapTest {

    @Test
    void rejectsInvalidSettingsWithoutEchoingThem() {
        String longPassword = "x".repeat(73);
        String[][] cases = {
                {"not-an-email", "Valid-password-1", "PLATFORM_ADMIN_EMAIL is not a valid email address"},
                {"owner@example.com", "short", "PLATFORM_ADMIN_PASSWORD must be 8 to 72 bytes long"},
                {"owner@example.com", longPassword, "PLATFORM_ADMIN_PASSWORD must be 8 to 72 bytes long"},
                {"owner@example.com", "", "Set both PLATFORM_ADMIN_EMAIL and PLATFORM_ADMIN_PASSWORD, or neither"},
                {"", "Valid-password-1", "Set both PLATFORM_ADMIN_EMAIL and PLATFORM_ADMIN_PASSWORD, or neither"}};
        for (String[] c : cases) {
            // The repository is never reached: validation comes first.
            var bootstrap = new PlatformAdminBootstrap(null, new BCryptPasswordEncoder(), c[0], c[1]);
            assertThatThrownBy(() -> bootstrap.run(null)).as(c[2]).isInstanceOf(IllegalStateException.class)
                    .hasMessage(c[2]);
        }
    }

    @Test
    void emptySettingsDoNothing() throws Exception {
        // A null repository would throw if it were touched.
        new PlatformAdminBootstrap(null, new BCryptPasswordEncoder(), "", "").run(null);
    }
}
