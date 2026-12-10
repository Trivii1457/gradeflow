package com.autograder.shared;

import java.util.UUID;

/**
 * Authentication context exposed to domain modules without Spring Security coupling.
 * The organization fields are null only for {@link UserRole#PLATFORM_ADMIN}.
 */
public record AuthenticatedUser(UUID userId, String email, UserRole role, UUID organizationId,
                                String organizationSlug) {
}
