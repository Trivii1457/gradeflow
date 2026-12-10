package com.autograder.identity;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;

public interface UserRepository extends JpaRepository<User, UUID> {
    Optional<User> findByOrganizationIdAndEmail(UUID organizationId, String email);
    List<User> findByEmailAndOrganizationIdIsNotNull(String email);
    boolean existsByOrganizationIdAndEmail(UUID organizationId, String email);
    List<User> findByOrganizationIdOrderByCreatedAtAsc(UUID organizationId);

    /** The platform owner is the only user without an organization. */
    Optional<User> findByOrganizationIdIsNullAndEmail(String email);
}
