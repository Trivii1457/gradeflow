package com.autograder.appapi;

import com.autograder.shared.AuthenticatedUser;
import com.autograder.shared.CurrentUserProvider;
import com.autograder.shared.UserRole;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class MeController {

    private final CurrentUserProvider currentUser;

    public MeController(CurrentUserProvider currentUser) {
        this.currentUser = currentUser;
    }

    public record MeResponse(UUID id, String email, UserRole role, UUID organizationId, String organizationSlug) { }

    // ponytail: reads the token only; no DB lookup, so it can lag behind profile changes until the token expires.
    @GetMapping("/api/v1/me")
    public MeResponse me() {
        AuthenticatedUser user = currentUser.requireUser();
        return new MeResponse(user.userId(), user.email(), user.role(), user.organizationId(), user.organizationSlug());
    }
}
