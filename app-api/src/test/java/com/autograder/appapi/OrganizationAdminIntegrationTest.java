package com.autograder.appapi;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.RabbitMQContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/** The organization's ADMIN reads and manages its own organization. */
@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestPropertySource(properties = {"security.jwt.secret=test-secret-test-secret-test-secret-0123",
        "platform.admin.email=" + OrganizationAdminIntegrationTest.OWNER,
        "platform.admin.password=" + OrganizationAdminIntegrationTest.OWNER_PASSWORD})
class OrganizationAdminIntegrationTest {

    static final String OWNER = "owner@example.com";
    static final String OWNER_PASSWORD = "Owner-password-1";

    @Container @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");

    @Container @ServiceConnection
    static RabbitMQContainer rabbit = new RabbitMQContainer("rabbitmq:3-management-alpine");

    @Autowired TestRestTemplate rest;
    @Autowired JdbcTemplate jdbc;
    @Autowired DataSource dataSource;

    @Test
    void adminReadsItsOrganizationWithCourseUsage() {
        String slug = slug();
        String admin = signup(slug);
        call(admin, HttpMethod.POST, "/api/v1/courses", Map.of("name", "C1"));
        call(admin, HttpMethod.POST, "/api/v1/courses", Map.of("name", "C2"));

        ResponseEntity<Map> response = call(admin, HttpMethod.GET, "/api/v1/organization", null);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).containsEntry("slug", slug).containsEntry("name", "Org")
                .containsEntry("plan", "BASIC").containsEntry("requestedPlan", null).containsEntry("maxCourses", 4)
                .containsEntry("courses", 2).containsEntry("teacherCode", teacherCode(slug))
                .containsEntry("active", true).containsKey("id");
    }

    @Test
    void rotatingTheTeacherCodeInvalidatesTheOldOne() {
        String slug = slug();
        String admin = signup(slug);
        String old = teacherCode(slug);

        ResponseEntity<Map> rotated = call(admin, HttpMethod.POST, "/api/v1/organization/teacher-code", null);
        assertThat(rotated.getStatusCode()).isEqualTo(HttpStatus.OK);
        String fresh = (String) rotated.getBody().get("teacherCode");
        assertThat(fresh).matches("[0-9A-F]{12}").isNotEqualTo(old).isEqualTo(teacherCode(slug));

        ResponseEntity<Map> withOld = register(slug, "t1@example.com", "TEACHER", old);
        assertThat(withOld.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(withOld.getBody()).containsEntry("detail", "Invalid teacher signup code");
        assertThat(register(slug, "t1@example.com", "TEACHER", fresh).getStatusCode()).isEqualTo(HttpStatus.CREATED);
    }

    @Test
    void membersFilterByRoleWithinTheOrganization() {
        String slug = slug();
        String admin = signup(slug);
        register(slug, "teacher@example.com", "TEACHER", teacherCode(slug));
        register(slug, "s1@example.com", "STUDENT", null);
        register(slug, "s2@example.com", "STUDENT", null);
        String other = slug();
        signup(other);
        register(other, "s3@example.com", "STUDENT", null);

        List<Map> all = members(admin, "");
        assertThat(all).extracting(m -> m.get("email")).containsExactlyInAnyOrder(
                "admin@example.com", "teacher@example.com", "s1@example.com", "s2@example.com");
        assertThat(all.get(0)).containsOnlyKeys("id", "email", "fullName", "role", "createdAt");
        assertThat(members(admin, "?role=STUDENT")).extracting(m -> m.get("email"))
                .containsExactlyInAnyOrder("s1@example.com", "s2@example.com");
        assertThat(members(admin, "?role=TEACHER")).extracting(m -> m.get("role")).containsExactly("TEACHER");
    }

    @Test
    void planRequestReachesTheOwnerAndRequestingTheCurrentPlanClearsIt() {
        String slug = slug();
        String admin = signup(slug);

        ResponseEntity<Map> requested = call(admin, HttpMethod.PUT, "/api/v1/organization/plan-request",
                Map.of("plan", "PRO"));
        assertThat(requested.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(requested.getBody()).containsEntry("plan", "BASIC").containsEntry("requestedPlan", "PRO");
        assertThat(ownerRow(slug)).containsEntry("requestedPlan", "PRO");

        ResponseEntity<Map> cleared = call(admin, HttpMethod.PUT, "/api/v1/organization/plan-request",
                Map.of("plan", "BASIC"));
        assertThat(cleared.getBody()).containsEntry("plan", "BASIC").containsEntry("requestedPlan", null);
        assertThat(ownerRow(slug)).containsEntry("requestedPlan", null);
    }

    @Test
    void onlyTheOrganizationAdminManagesIt() {
        String slug = slug();
        signup(slug);
        String teacher = (String) register(slug, "t@example.com", "TEACHER", teacherCode(slug)).getBody()
                .get("accessToken");
        String student = (String) register(slug, "s@example.com", "STUDENT", null).getBody().get("accessToken");
        String owner = ownerToken();
        for (String token : List.of(teacher, student, owner)) {
            for (Object[] call : new Object[][] {
                    {HttpMethod.GET, "/api/v1/organization", null},
                    {HttpMethod.POST, "/api/v1/organization/teacher-code", null},
                    {HttpMethod.GET, "/api/v1/organization/members", null},
                    {HttpMethod.PUT, "/api/v1/organization/plan-request", Map.of("plan", "PRO")}}) {
                ResponseEntity<Map> response = call(token, (HttpMethod) call[0], (String) call[1], call[2]);
                assertThat(response.getStatusCode()).as(call[0] + " " + call[1]).isEqualTo(HttpStatus.FORBIDDEN);
                assertThat(response.getBody()).as(call[0] + " " + call[1])
                        .containsEntry("detail", "Insufficient permissions");
            }
        }
        assertThat(jdbc.queryForObject("select requested_plan from organizations where slug = ?", String.class, slug))
                .isNull();
    }

    /**
     * An ADMIN write that waits for the row while the owner's suspension commits must not write back the old
     * {@code active}: Hibernate writes every column, so only reading the row under its lock prevents the lost update.
     */
    @Test
    void adminWriteDoesNotUndoAConcurrentSuspension() throws Exception {
        String slug = slug();
        String admin = signup(slug);
        try (Connection owner = dataSource.getConnection()) {
            owner.setAutoCommit(false);
            try (var update = owner.prepareStatement("update organizations set active = false where slug = ?")) {
                update.setString(1, slug);
                update.executeUpdate();
            }
            // The filter still sees the committed active = true, so the request reaches the service and waits there.
            CompletableFuture<ResponseEntity<Map>> rotation = CompletableFuture.supplyAsync(
                    () -> call(admin, HttpMethod.POST, "/api/v1/organization/teacher-code", null));
            long deadline = System.currentTimeMillis() + 10_000;
            while (jdbc.queryForObject("select count(*) from pg_stat_activity where wait_event_type = 'Lock'",
                    Integer.class) == 0) {
                assertThat(rotation).as("the rotation must wait for the owner's row lock").isNotDone();
                assertThat(System.currentTimeMillis()).as("waiting for the lock").isLessThan(deadline);
                Thread.sleep(20);
            }
            owner.commit();
            assertThat(rotation.get(10, TimeUnit.SECONDS).getStatusCode()).isEqualTo(HttpStatus.OK);
        }
        assertThat(jdbc.queryForObject("select active from organizations where slug = ?", Boolean.class, slug))
                .isFalse();
    }

    private Map ownerRow(String slug) {
        List<Map> rows = rest.exchange("/api/v1/platform/organizations", HttpMethod.GET, entity(ownerToken(), null),
                List.class).getBody();
        return rows.stream().filter(r -> slug.equals(r.get("slug"))).findFirst().orElseThrow();
    }

    private String ownerToken() {
        ResponseEntity<Map> login = rest.postForEntity("/api/v1/auth/platform/login",
                Map.of("email", OWNER, "password", OWNER_PASSWORD), Map.class);
        assertThat(login.getStatusCode()).isEqualTo(HttpStatus.OK);
        return (String) login.getBody().get("accessToken");
    }

    private List<Map> members(String token, String query) {
        ResponseEntity<List> response = rest.exchange("/api/v1/organization/members" + query, HttpMethod.GET,
                entity(token, null), List.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        return response.getBody();
    }

    private static String slug() {
        return "org-" + UUID.randomUUID().toString().substring(0, 8);
    }

    private String teacherCode(String slug) {
        return jdbc.queryForObject("select teacher_code from organizations where slug = ?", String.class, slug);
    }

    private String signup(String slug) {
        ResponseEntity<Map> response = rest.postForEntity("/api/v1/organizations", Map.of("organizationName", "Org",
                "slug", slug, "plan", "BASIC", "email", "admin@example.com", "password", "Password123!",
                "fullName", "Admin"), Map.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        return (String) response.getBody().get("accessToken");
    }

    private ResponseEntity<Map> register(String slug, String email, String role, String teacherCode) {
        Map<String, Object> body = new java.util.HashMap<>(Map.of("organization", slug, "email", email,
                "password", "Password123!", "fullName", "User", "role", role));
        body.put("teacherCode", teacherCode);
        return rest.postForEntity("/api/v1/auth/register", body, Map.class);
    }

    private ResponseEntity<Map> call(String token, HttpMethod method, String url, Object body) {
        return rest.exchange(url, method, entity(token, body), Map.class);
    }

    private HttpEntity<Object> entity(String token, Object body) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(token);
        headers.setContentType(MediaType.APPLICATION_JSON);
        return new HttpEntity<>(body, headers);
    }
}
