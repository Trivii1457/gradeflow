package com.autograder.appapi;

import com.autograder.assignments.CourseRepository;
import com.autograder.identity.Organization;
import com.autograder.identity.OrganizationService;
import com.autograder.identity.Plan;
import com.autograder.shared.CurrentUserProvider;
import com.autograder.shared.UserRole;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** The organization ADMIN's own organization. */
@RestController
@RequestMapping("/api/v1/organization")
public class OrganizationAdminController {

    private final OrganizationService organizations;
    private final CourseRepository courses;
    private final CurrentUserProvider currentUser;

    public OrganizationAdminController(OrganizationService organizations, CourseRepository courses,
                                       CurrentUserProvider currentUser) {
        this.organizations = organizations;
        this.courses = courses;
        this.currentUser = currentUser;
    }

    public record OrganizationDetails(UUID id, String name, String slug, Plan plan, Plan requestedPlan, int maxCourses,
                                      long courses, String teacherCode, boolean active) { }

    public record TeacherCode(String teacherCode) { }

    public record Member(UUID id, String email, String fullName, UserRole role, Instant createdAt) { }

    public record PlanRequest(@NotNull Plan plan) { }

    @GetMapping
    public OrganizationDetails organization() {
        return details(organizations.organization(currentUser.requireUser()));
    }

    @PostMapping("/teacher-code")
    public TeacherCode rotateTeacherCode() {
        return new TeacherCode(organizations.rotateTeacherCode(currentUser.requireUser()).getTeacherCode());
    }

    @GetMapping("/members")
    public List<Member> members(@RequestParam(required = false) UserRole role) {
        return organizations.members(currentUser.requireUser(), role).stream()
                .map(u -> new Member(u.getId(), u.getEmail(), u.getFullName(), u.getRole(), u.getCreatedAt()))
                .toList();
    }

    @PutMapping("/plan-request")
    public OrganizationDetails requestPlan(@Valid @RequestBody PlanRequest request) {
        return details(organizations.requestPlan(currentUser.requireUser(), request.plan()));
    }

    private OrganizationDetails details(Organization o) {
        return new OrganizationDetails(o.getId(), o.getName(), o.getSlug(), o.getPlan(), o.getRequestedPlan(),
                o.getPlan().maxCourses(), courses.countByOrganizationId(o.getId()), o.getTeacherCode(), o.isActive());
    }
}
