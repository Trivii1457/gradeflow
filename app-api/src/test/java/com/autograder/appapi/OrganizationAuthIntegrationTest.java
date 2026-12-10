package com.autograder.appapi;

import static org.assertj.core.api.Assertions.assertThat;

import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import java.nio.charset.StandardCharsets;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.RabbitMQContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/** Organization signup, organization-scoped register and login, and the organization in the token. */
@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestPropertySource(properties = "security.jwt.secret=" + OrganizationAuthIntegrationTest.SECRET)
class OrganizationAuthIntegrationTest {

    static final String SECRET = "test-secret-test-secret-test-secret-0123";

    @Container @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");

    @Container @ServiceConnection
    static RabbitMQContainer rabbit = new RabbitMQContainer("rabbitmq:3-management-alpine");

    @Autowired TestRestTemplate rest;
    @Autowired JdbcTemplate jdbc;

    @Test
    void signupCreatesOrganizationAndAdminSession() {
        ResponseEntity<Map> response = signup("Colegio-Uno ", "BASIC");
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        Map body = response.getBody();
        assertThat((String) body.get("accessToken")).isNotBlank();
        assertThat((Map) body.get("user")).containsEntry("role", "ADMIN");
        assertThat((Map) body.get("organization")).containsEntry("slug", "colegio-uno")
                .containsEntry("plan", "BASIC").containsEntry("requestedPlan", null);
    }

    @Test
    void choosingProStartsBasicWithRequest() {
        Map organization = (Map) signup(slug(), "PRO").getBody().get("organization");
        assertThat(organization).containsEntry("plan", "BASIC").containsEntry("requestedPlan", "PRO");
    }

    @Test
    void slugRules() {
        String taken = slug();
        assertThat(signup(taken, "BASIC").getStatusCode()).isEqualTo(HttpStatus.CREATED);
        ResponseEntity<Map> again = signup(taken, "BASIC");
        assertThat(again.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(again.getBody()).containsEntry("detail", "Organization slug already taken");
        for (String bad : new String[] {"admin", "api", "app", "platform", "www", "ab", "-abc"}) {
            assertThat(signup(bad, "BASIC").getStatusCode()).as(bad).isEqualTo(HttpStatus.BAD_REQUEST);
        }
    }

    @Test
    void teacherNeedsTheOrganizationCode() {
        String a = organization();
        String b = organization();
        ResponseEntity<Map> wrong = register(a, "t@example.com", "Password123!", "TEACHER", teacherCode(b));
        assertThat(wrong.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(wrong.getBody()).containsEntry("detail", "Invalid teacher signup code");
        assertThat(register(a, "t@example.com", "Password123!", "TEACHER", teacherCode(a)).getStatusCode())
                .isEqualTo(HttpStatus.CREATED);
    }

    @Test
    void sameEmailInTwoOrganizationsIsTwoAccounts() {
        String a = organization();
        String b = organization();
        assertThat(register(a, "same@example.com", "Password-A1", "STUDENT", null).getStatusCode())
                .isEqualTo(HttpStatus.CREATED);
        assertThat(register(b, "same@example.com", "Password-B2", "STUDENT", null).getStatusCode())
                .isEqualTo(HttpStatus.CREATED);
        assertThat(login(b, "same@example.com", "Password-A1").getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        for (String[] account : new String[][] {{a, "Password-A1"}, {b, "Password-B2"}}) {
            ResponseEntity<Map> login = login(account[0], "same@example.com", account[1]);
            assertThat(login.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(me((String) login.getBody().get("accessToken")).getBody())
                    .containsEntry("organizationSlug", account[0]);
        }
    }

    @Test
    void loginWithUnknownOrganizationIs401() {
        ResponseEntity<Map> response = login("no-such-org", "x@example.com", "Password123!");
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(response.getBody()).containsEntry("detail", "Invalid credentials");
    }

    @Test
    void tokenWithoutOrganizationClaimIs401() {
        String token = Jwts.builder().subject(UUID.randomUUID().toString())
                .claim("email", "t@example.com").claim("role", "TEACHER")
                .expiration(new Date(System.currentTimeMillis() + 60_000))
                .signWith(Keys.hmacShaKeyFor(SECRET.getBytes(StandardCharsets.UTF_8))).compact();
        assertThat(me(token).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    void publicPlans() {
        ResponseEntity<List> response = rest.getForEntity("/api/v1/public/plans", List.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).isEqualTo(List.of(
                Map.of("code", "BASIC", "maxCourses", 4), Map.of("code", "PRO", "maxCourses", 15)));
    }

    @Test
    void meShowsOrganization() {
        Map body = signup(slug(), "BASIC").getBody();
        Map organization = (Map) body.get("organization");
        assertThat(me((String) body.get("accessToken")).getBody())
                .containsEntry("organizationId", organization.get("id"))
                .containsEntry("organizationSlug", organization.get("slug"));
    }

    /** Signup and login run as the table owner, so a leftover token of another organization must not scope them. */
    @Test
    void staleTokenOfAnotherOrganizationIsIgnoredBySignupAndLogin() {
        Map signedUp = signup(slug(), "BASIC").getBody();
        String tokenA = (String) signedUp.get("accessToken");
        String b = slug();
        Map<String, Object> signupB = Map.of("organizationName", "B", "slug", b, "plan", "BASIC",
                "email", "admin@example.com", "password", "Password123!", "fullName", "Admin");
        assertThat(post("/api/v1/organizations", signupB, tokenA).getStatusCode()).isEqualTo(HttpStatus.CREATED);

        Map<String, Object> registerB = Map.of("organization", b, "email", "s@example.com",
                "password", "Password123!", "fullName", "User", "role", "STUDENT");
        assertThat(post("/api/v1/auth/register", registerB, tokenA).getStatusCode()).isEqualTo(HttpStatus.CREATED);

        ResponseEntity<Map> login = post("/api/v1/auth/login",
                Map.of("organization", b, "email", "admin@example.com", "password", "Password123!"), tokenA);
        assertThat(login.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(me((String) login.getBody().get("accessToken")).getBody()).containsEntry("organizationSlug", b);
    }

    private ResponseEntity<Map> post(String url, Object body, String token) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(token);
        return rest.exchange(url, HttpMethod.POST, new HttpEntity<>(body, headers), Map.class);
    }

    private static String slug() {
        return "org-" + UUID.randomUUID().toString().substring(0, 8);
    }

    /** Signs up a new organization and returns its slug. */
    private String organization() {
        String slug = slug();
        assertThat(signup(slug, "BASIC").getStatusCode()).isEqualTo(HttpStatus.CREATED);
        return slug;
    }

    private String teacherCode(String slug) {
        return jdbc.queryForObject("SELECT teacher_code FROM organizations WHERE slug = ?", String.class, slug);
    }

    private ResponseEntity<Map> signup(String slug, String plan) {
        return rest.postForEntity("/api/v1/organizations", Map.of("organizationName", "Colegio Uno", "slug", slug,
                "plan", plan, "email", "admin@example.com", "password", "Password123!", "fullName", "Admin"), Map.class);
    }

    private ResponseEntity<Map> register(String slug, String email, String password, String role, String teacherCode) {
        Map<String, Object> body = new HashMap<>(Map.of("organization", slug, "email", email, "password", password,
                "fullName", "User", "role", role));
        body.put("teacherCode", teacherCode);
        return rest.postForEntity("/api/v1/auth/register", body, Map.class);
    }

    private ResponseEntity<Map> login(String slug, String email, String password) {
        return rest.postForEntity("/api/v1/auth/login",
                Map.of("organization", slug, "email", email, "password", password), Map.class);
    }

    private ResponseEntity<Map> me(String token) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(token);
        return rest.exchange("/api/v1/me", HttpMethod.GET, new HttpEntity<>(headers), Map.class);
    }
}
