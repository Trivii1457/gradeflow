package com.autograder.assignments;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;

public interface CourseRepository extends JpaRepository<Course, UUID> {
    Optional<Course> findByInviteCodeAndOrganizationId(String inviteCode, UUID organizationId);
    List<Course> findByOrganizationId(UUID organizationId);
    long countByOrganizationId(UUID organizationId);
    List<Course> findByTeacherId(UUID teacherId);
    boolean existsByInviteCode(String inviteCode);
}
