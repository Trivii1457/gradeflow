package com.autograder.identity;

import com.autograder.shared.AuthenticatedUser;
import com.autograder.shared.BusinessException;
import com.autograder.shared.UserRole;
import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * The ADMIN's management of its own organization and the platform owner's control over every organization.
 * Writes lock the row first: Hibernate writes every column back, so two overlapping writes would otherwise let the
 * later one undo the other (for example restore {@code active} after a suspension).
 */
@Service
public class OrganizationService {

    private final OrganizationRepository organizations;
    private final UserRepository users;

    public OrganizationService(OrganizationRepository organizations, UserRepository users) {
        this.organizations = organizations;
        this.users = users;
    }

    @Transactional(readOnly = true)
    public Organization organization(AuthenticatedUser user) {
        requireAdmin(user);
        return organizations.findById(user.organizationId()).orElseThrow();
    }

    /** The previous code stops working at once. */
    @Transactional
    public Organization rotateTeacherCode(AuthenticatedUser user) {
        Organization organization = ownForUpdate(user);
        organization.setTeacherCode(AuthService.newTeacherCode());
        return organization;
    }

    /** All members, oldest first; {@code role} null means every role. */
    @Transactional(readOnly = true)
    public List<User> members(AuthenticatedUser user, UserRole role) {
        requireAdmin(user);
        // shortcut: filters in memory, fine for one organization's members; move to the query if lists grow large.
        return users.findByOrganizationIdOrderByCreatedAtAsc(user.organizationId()).stream()
                .filter(member -> role == null || member.getRole() == role).toList();
    }

    @Transactional
    public Organization requestPlan(AuthenticatedUser user, Plan plan) {
        Organization organization = ownForUpdate(user);
        organization.requestPlan(plan);
        return organization;
    }

    @Transactional
    public Organization setPlan(AuthenticatedUser user, UUID organizationId, Plan plan) {
        Organization organization = findForUpdate(user, organizationId);
        organization.setPlan(plan);
        return organization;
    }

    @Transactional
    public Organization setActive(AuthenticatedUser user, UUID organizationId, boolean active) {
        Organization organization = findForUpdate(user, organizationId);
        organization.setActive(active);
        return organization;
    }

    public static void requirePlatformAdmin(AuthenticatedUser user) {
        if (user.role() != UserRole.PLATFORM_ADMIN) {
            throw new BusinessException(403, "Insufficient permissions");
        }
    }

    private Organization ownForUpdate(AuthenticatedUser user) {
        requireAdmin(user);
        return organizations.findForUpdateById(user.organizationId()).orElseThrow();
    }

    private Organization findForUpdate(AuthenticatedUser user, UUID organizationId) {
        requirePlatformAdmin(user);
        return organizations.findForUpdateById(organizationId)
                .orElseThrow(() -> new BusinessException(404, "Organization not found"));
    }

    private static void requireAdmin(AuthenticatedUser user) {
        if (user.role() != UserRole.ADMIN) {
            throw new BusinessException(403, "Insufficient permissions");
        }
    }
}
