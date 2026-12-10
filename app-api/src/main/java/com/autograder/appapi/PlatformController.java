package com.autograder.appapi;

import com.autograder.identity.OrganizationService;
import com.autograder.identity.Plan;
import com.autograder.shared.CurrentUserProvider;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * The platform owner's panel. Its queries run outside any tenant transaction, as the table owner, so they see every
 * organization: each endpoint checks PLATFORM_ADMIN before reading anything.
 */
@RestController
@RequestMapping("/api/v1/platform")
public class PlatformController {

    // Usage spans modules identity cannot depend on (courses, submissions), so it is counted here.
    private static final String ROWS = """
            select o.id, o.name, o.slug, o.plan, o.requested_plan, o.active, o.created_at,
                   (select count(*) from users u where u.organization_id = o.id and u.role = 'ADMIN') as admins,
                   (select count(*) from users u where u.organization_id = o.id and u.role = 'TEACHER') as teachers,
                   (select count(*) from users u where u.organization_id = o.id and u.role = 'STUDENT') as students,
                   (select count(*) from courses c where c.organization_id = o.id) as courses,
                   (select count(*) from submissions s where s.organization_id = o.id) as submissions
            from organizations o
            """;

    private final OrganizationService organizations;
    private final CurrentUserProvider currentUser;
    private final JdbcTemplate jdbc;

    public PlatformController(OrganizationService organizations, CurrentUserProvider currentUser, JdbcTemplate jdbc) {
        this.organizations = organizations;
        this.currentUser = currentUser;
        this.jdbc = jdbc;
    }

    public record OrganizationRow(UUID id, String name, String slug, Plan plan, Plan requestedPlan, boolean active,
                                  Instant createdAt, long admins, long teachers, long students, long courses,
                                  long submissions) { }

    public record Summary(long organizations, long users, long courses, long submissions, long pendingPlanRequests) { }

    public record ActiveRequest(@NotNull Boolean active) { }

    @GetMapping("/summary")
    public Summary summary() {
        List<OrganizationRow> rows = organizations();
        return new Summary(rows.size(),
                rows.stream().mapToLong(r -> r.admins() + r.teachers() + r.students()).sum(),
                rows.stream().mapToLong(OrganizationRow::courses).sum(),
                rows.stream().mapToLong(OrganizationRow::submissions).sum(),
                rows.stream().filter(r -> r.requestedPlan() != null).count());
    }

    @GetMapping("/organizations")
    public List<OrganizationRow> organizations() {
        OrganizationService.requirePlatformAdmin(currentUser.requireUser());
        return jdbc.query(ROWS + "order by o.created_at, o.slug", PlatformController::row);
    }

    @PutMapping("/organizations/{id}/plan")
    public OrganizationRow setPlan(@PathVariable UUID id,
                                   @Valid @RequestBody OrganizationAdminController.PlanRequest request) {
        organizations.setPlan(currentUser.requireUser(), id, request.plan());
        return jdbc.queryForObject(ROWS + "where o.id = ?", PlatformController::row, id);
    }

    @PutMapping("/organizations/{id}/active")
    public OrganizationRow setActive(@PathVariable UUID id, @Valid @RequestBody ActiveRequest request) {
        organizations.setActive(currentUser.requireUser(), id, request.active());
        return jdbc.queryForObject(ROWS + "where o.id = ?", PlatformController::row, id);
    }

    private static OrganizationRow row(ResultSet rs, int rowNum) throws SQLException {
        String requested = rs.getString("requested_plan");
        return new OrganizationRow(rs.getObject("id", UUID.class), rs.getString("name"), rs.getString("slug"),
                Plan.valueOf(rs.getString("plan")), requested == null ? null : Plan.valueOf(requested),
                rs.getBoolean("active"), rs.getTimestamp("created_at").toInstant(), rs.getLong("admins"),
                rs.getLong("teachers"), rs.getLong("students"), rs.getLong("courses"), rs.getLong("submissions"));
    }
}
