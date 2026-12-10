package com.autograder.identity;

import jakarta.persistence.LockModeType;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;

public interface OrganizationRepository extends JpaRepository<Organization, UUID> {
    Optional<Organization> findBySlug(String slug);
    boolean existsBySlug(String slug);
    boolean existsByIdAndActiveTrue(UUID id);
    boolean existsByIdAndActiveFalse(UUID id);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    Optional<Organization> findForUpdateById(UUID id);
}
