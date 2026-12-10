package com.autograder.appapi;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.DefaultApplicationArguments;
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
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.TestPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.RabbitMQContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/** The platform owner's login, panel and organization suspension. */
@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestPropertySource(properties = {"security.jwt.secret=test-secret-test-secret-test-secret-0123",
        "platform.admin.email=" + PlatformIntegrationTest.OWNER,
        "platform.admin.password=" + PlatformIntegrationTest.OWNER_PASSWORD})
class PlatformIntegrationTest {

    static final String OWNER = "owner@example.com";
    static final String OWNER_PASSWORD = "Owner-password-1";

    @Container @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");

    @Container @ServiceConnection
    static RabbitMQContainer rabbit = new RabbitMQContainer("rabbitmq:3-management-alpine");

    @Autowired TestRestTemplate rest;
    @Autowired JdbcTemplate jdbc;
    @Autowired PlatformAdminBootstrap bootstrap;
    @Autowired PasswordEncoder passwordEncoder;

    @Test
    void ownerLogsInOnlyThroughPlatformLogin() {
        ResponseEntity<Map> login = platformLogin(OWNER, OWNER_PASSWORD);
        assertThat(login.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat((Map) login.getBody().get("user")).containsEntry("role", "PLATFORM_ADMIN")
                .containsEntry("email", OWNER);
        assertThat(login.getBody()).containsEntry("organization", null);
        assertThat(me((String) login.getBody().get("accessToken")).getBody())
                .containsEntry("role", "PLATFORM_ADMIN").containsEntry("organizationId", null);

        ResponseEntity<Map> wrong = platformLogin(OWNER, "Wrong-password-1");
        assertThat(wrong.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(wrong.getBody()).containsEntry("detail", "Invalid credentials");
        for (String slug : List.of("demo", organization())) {
            assertThat(login(slug, OWNER, OWNER_PASSWORD).getStatusCode()).as(slug).isEqualTo(HttpStatus.UNAUTHORIZED);
        }

        String slug = slug();
        signup(slug, OWNER, OWNER_PASSWORD); // an organization user with the owner's very credentials
        assertThat(platformLogin(OWNER, OWNER_PASSWORD).getBody().get("user")).asInstanceOf(
                org.assertj.core.api.InstanceOfAssertFactories.MAP).containsEntry("role", "PLATFORM_ADMIN");
        assertThat(platformLogin("admin@example.com", "Password123!").getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    void summaryCountsMatch() {
        organization();
        Map summary = call(owner(), HttpMethod.GET, "/api/v1/platform/summary", null).getBody();
        assertThat(summary).containsOnlyKeys("organizations", "users", "courses", "submissions", "pendingPlanRequests");
        assertThat(summary).containsEntry("organizations", count("select count(*) from organizations"))
                .containsEntry("users", count("select count(*) from users where organization_id is not null"))
                .containsEntry("courses", count("select count(*) from courses"))
                .containsEntry("submissions", count("select count(*) from submissions"))
                .containsEntry("pendingPlanRequests",
                        count("select count(*) from organizations where requested_plan is not null"));
    }

    @Test
    void listShowsUsagePerOrganization() {
        String slug = slug();
        signup(slug, "admin@example.com", "Password123!");
        String teacher = register(slug, "t@example.com", "TEACHER");
        String student = register(slug, "s@example.com", "STUDENT");
        register(slug, "s2@example.com", "STUDENT");
        Map course = call(teacher, HttpMethod.POST, "/api/v1/courses", Map.of("name", "C")).getBody();
        call(student, HttpMethod.POST, "/api/v1/courses/join", Map.of("inviteCode", course.get("inviteCode")));
        String url = "/api/v1/assignments/" + call(teacher, HttpMethod.POST,
                "/api/v1/courses/" + course.get("id") + "/assignments", Map.of("title", "A")).getBody().get("id");
        call(teacher, HttpMethod.PUT, url + "/test-cases",
                List.of(Map.of("name", "t", "stdin", "1", "expectedOutput", "1", "hidden", false)));
        call(teacher, HttpMethod.PUT, url + "/rubric", List.of(Map.of("name", "S", "description", "d", "maxScore", 5)));
        assertThat(call(student, HttpMethod.POST, url + "/submissions",
                Map.of("files", List.of(Map.of("path", "main.py", "content", "print(1)")))).getStatusCode())
                .isEqualTo(HttpStatus.ACCEPTED);

        Map row = row(slug);
        assertThat(row).containsOnlyKeys("id", "name", "slug", "plan", "requestedPlan", "active", "createdAt",
                "admins", "teachers", "students", "courses", "submissions");
        assertThat(row).containsEntry("plan", "BASIC").containsEntry("active", true).containsEntry("admins", 1)
                .containsEntry("teachers", 1).containsEntry("students", 2).containsEntry("courses", 1)
                .containsEntry("submissions", 1);
    }

    @Test
    void settingProLiftsTheCourseLimitAndClearsTheRequest() {
        String slug = slug();
        String admin = signup(slug, "admin@example.com", "Password123!");
        call(admin, HttpMethod.PUT, "/api/v1/organization/plan-request", Map.of("plan", "PRO"));
        for (int i = 0; i < 4; i++) {
            call(admin, HttpMethod.POST, "/api/v1/courses", Map.of("name", "C"));
        }
        assertThat(call(admin, HttpMethod.POST, "/api/v1/courses", Map.of("name", "C")).getStatusCode())
                .isEqualTo(HttpStatus.PAYMENT_REQUIRED);

        ResponseEntity<Map> updated = call(owner(), HttpMethod.PUT,
                "/api/v1/platform/organizations/" + row(slug).get("id") + "/plan", Map.of("plan", "PRO"));
        assertThat(updated.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(updated.getBody()).containsEntry("slug", slug).containsEntry("plan", "PRO")
                .containsEntry("requestedPlan", null).containsEntry("courses", 4);
        assertThat(call(admin, HttpMethod.POST, "/api/v1/courses", Map.of("name", "C")).getStatusCode())
                .isEqualTo(HttpStatus.OK);
    }

    @Test
    void suspendingBlocksTheOrganizationAndReactivatingRestoresIt() {
        String slug = slug();
        String admin = signup(slug, "admin@example.com", "Password123!");
        String active = "/api/v1/platform/organizations/" + row(slug).get("id") + "/active";

        ResponseEntity<Map> suspended = call(owner(), HttpMethod.PUT, active, Map.of("active", false));
        assertThat(suspended.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(suspended.getBody()).containsEntry("active", false);
        ResponseEntity<Map> login = login(slug, "admin@example.com", "Password123!");
        assertThat(login.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(login.getBody()).containsEntry("detail", "Organization is suspended");
        ResponseEntity<Map> registered = rest.postForEntity("/api/v1/auth/register", Map.of("organization", slug,
                "email", "s@example.com", "password", "Password123!", "fullName", "S", "role", "STUDENT"), Map.class);
        assertThat(registered.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(registered.getBody()).containsEntry("detail", "Organization is suspended");
        assertThat(me(admin).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(call(admin, HttpMethod.GET, "/api/v1/courses", null).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);

        assertThat(call(owner(), HttpMethod.PUT, active, Map.of("active", true)).getBody())
                .containsEntry("active", true);
        assertThat(login(slug, "admin@example.com", "Password123!").getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(me(admin).getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    void onlyTheOwnerUsesThePanel() {
        String slug = slug();
        String admin = signup(slug, "admin@example.com", "Password123!");
        String teacher = register(slug, "t@example.com", "TEACHER");
        String student = register(slug, "s@example.com", "STUDENT");
        String id = "/api/v1/platform/organizations/" + row(slug).get("id");
        Object[][] calls = {
                {HttpMethod.GET, "/api/v1/platform/summary", null},
                {HttpMethod.GET, "/api/v1/platform/organizations", null},
                {HttpMethod.PUT, id + "/plan", Map.of("plan", "PRO")},
                {HttpMethod.PUT, id + "/active", Map.of("active", false)}};
        for (String token : List.of(admin, teacher, student)) {
            for (Object[] call : calls) {
                ResponseEntity<String> response = rest.exchange((String) call[1], (HttpMethod) call[0],
                        entity(token, call[2]), String.class);
                assertThat(response.getStatusCode()).as(call[0] + " " + call[1]).isEqualTo(HttpStatus.FORBIDDEN);
                assertThat(response.getBody()).as(call[0] + " " + call[1]).contains("Insufficient permissions");
            }
        }
        assertThat(row(slug)).containsEntry("plan", "BASIC").containsEntry("active", true);

        String unknown = "/api/v1/platform/organizations/" + UUID.randomUUID();
        for (Object[] call : new Object[][] {{"/plan", Map.of("plan", "PRO")}, {"/active", Map.of("active", false)}}) {
            ResponseEntity<Map> response = call(owner(), HttpMethod.PUT, unknown + call[0], call[1]);
            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
            assertThat(response.getBody()).containsEntry("detail", "Organization not found");
        }
    }

    /** A changed PLATFORM_ADMIN_PASSWORD takes effect on the next start. */
    @Test
    void bootstrapUpdatesTheOwnerPasswordWhenItDiffers() throws Exception {
        jdbc.update("update users set password_hash = ? where email = ? and organization_id is null",
                passwordEncoder.encode("Old-password-1"), OWNER);
        assertThat(platformLogin(OWNER, OWNER_PASSWORD).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);

        bootstrap.run(new DefaultApplicationArguments());
        assertThat(platformLogin(OWNER, OWNER_PASSWORD).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(platformLogin(OWNER, "Old-password-1").getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        bootstrap.run(new DefaultApplicationArguments());
        assertThat(count("select count(*) from users where organization_id is null")).isEqualTo(1);
    }

    private int count(String sql) {
        return jdbc.queryForObject(sql, Integer.class);
    }

    private Map row(String slug) {
        List<Map> rows = rest.exchange("/api/v1/platform/organizations", HttpMethod.GET, entity(owner(), null),
                List.class).getBody();
        return rows.stream().filter(r -> slug.equals(r.get("slug"))).findFirst().orElseThrow();
    }

    private String owner() {
        ResponseEntity<Map> login = platformLogin(OWNER, OWNER_PASSWORD);
        assertThat(login.getStatusCode()).isEqualTo(HttpStatus.OK);
        return (String) login.getBody().get("accessToken");
    }

    private ResponseEntity<Map> platformLogin(String email, String password) {
        return rest.postForEntity("/api/v1/auth/platform/login", Map.of("email", email, "password", password),
                Map.class);
    }

    private ResponseEntity<Map> login(String slug, String email, String password) {
        return rest.postForEntity("/api/v1/auth/login",
                Map.of("organization", slug, "email", email, "password", password), Map.class);
    }

    private static String slug() {
        return "org-" + UUID.randomUUID().toString().substring(0, 8);
    }

    private String organization() {
        String slug = slug();
        signup(slug, "admin@example.com", "Password123!");
        return slug;
    }

    private String signup(String slug, String email, String password) {
        ResponseEntity<Map> response = rest.postForEntity("/api/v1/organizations", Map.of("organizationName", "Org",
                "slug", slug, "plan", "BASIC", "email", email, "password", password, "fullName", "Admin"), Map.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        return (String) response.getBody().get("accessToken");
    }

    private String register(String slug, String email, String role) {
        String teacherCode = jdbc.queryForObject("select teacher_code from organizations where slug = ?", String.class,
                slug);
        ResponseEntity<Map> response = rest.postForEntity("/api/v1/auth/register", Map.of("organization", slug,
                "email", email, "password", "Password123!", "fullName", "User", "role", role,
                "teacherCode", teacherCode), Map.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        return (String) response.getBody().get("accessToken");
    }

    private ResponseEntity<Map> me(String token) {
        return call(token, HttpMethod.GET, "/api/v1/me", null);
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
