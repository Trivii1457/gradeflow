package com.autograder.appapi;

import static org.assertj.core.api.Assertions.assertThat;

import com.autograder.grading.ReportService;
import com.autograder.shared.contracts.Report;
import com.autograder.submissions.Submission;
import com.autograder.submissions.SubmissionRepository;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.Date;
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
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.RabbitMQContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/** Users of one organization never reach another organization's data, and the plan caps its courses. */
@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestPropertySource(properties = "security.jwt.secret=" + TenantIsolationIntegrationTest.SECRET)
class TenantIsolationIntegrationTest {

    static final String SECRET = "test-secret-test-secret-test-secret-0123";

    @Container @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");

    @Container @ServiceConnection
    static RabbitMQContainer rabbit = new RabbitMQContainer("rabbitmq:3-management-alpine");

    @Autowired TestRestTemplate rest;
    @Autowired JdbcTemplate jdbc;
    @Autowired ReportService reports;
    @Autowired SubmissionRepository submissions;

    /** One organization with its users' tokens and the ids of what they created. */
    record Tenant(String slug, String admin, String teacher, String student, String courseId, String inviteCode,
                  String assignmentId, String submissionId) { }

    @Test
    void anotherOrganizationsDataIsNotFound() {
        Tenant a = tenant();
        Tenant b = tenant();

        for (String token : List.of(b.admin(), b.teacher(), b.student())) {
            List<?> courses = rest.exchange("/api/v1/courses", HttpMethod.GET, entity(token, null), List.class).getBody();
            assertThat(courses.stream().map(c -> ((Map) c).get("id")).toList()).containsExactly(b.courseId());
        }

        String assignment = "/api/v1/assignments/" + a.assignmentId();
        String submission = "/api/v1/submissions/" + a.submissionId();
        List<Object> cases = List.of(Map.of("name", "t", "stdin", "", "expectedOutput", "", "hidden", false));
        List<Object> rubric = List.of(Map.of("name", "Style", "description", "", "maxScore", 5));
        Object files = Map.of("files", List.of(Map.of("path", "main.py", "content", "print(1)")));
        // token, method, url, body: the admin may do everything, so every call reaches the organization check.
        List<Object[]> calls = new java.util.ArrayList<>();
        for (String token : List.of(b.admin(), b.teacher(), b.student())) {
            calls.add(new Object[] {token, HttpMethod.GET, "/api/v1/courses/" + a.courseId() + "/assignments", null});
            calls.add(new Object[] {token, HttpMethod.GET, assignment, null});
            calls.add(new Object[] {token, HttpMethod.GET, submission, null});
            calls.add(new Object[] {token, HttpMethod.GET, submission + "/report", null});
            calls.add(new Object[] {token, HttpMethod.GET, assignment + "/submissions", null});
        }
        for (String token : List.of(b.admin(), b.teacher())) {
            calls.add(new Object[] {token, HttpMethod.PUT, assignment + "/test-cases", cases});
            calls.add(new Object[] {token, HttpMethod.PUT, assignment + "/rubric", rubric});
            calls.add(new Object[] {token, HttpMethod.POST, "/api/v1/courses/" + a.courseId() + "/assignments",
                    Map.of("title", "X")});
            calls.add(new Object[] {token, HttpMethod.POST, submission + "/retry", null});
        }
        for (String token : List.of(b.admin(), b.student())) {
            calls.add(new Object[] {token, HttpMethod.POST, assignment + "/submissions", files});
        }
        jdbc.update("update submissions set status = 'FAILED' where id = ?::uuid", a.submissionId());
        for (Object[] call : calls) {
            ResponseEntity<Map> response = rest.exchange((String) call[2], (HttpMethod) call[1],
                    entity((String) call[0], call[3]), Map.class);
            assertThat(response.getStatusCode()).as(call[1] + " " + call[2]).isEqualTo(HttpStatus.NOT_FOUND);
            assertThat((String) response.getBody().get("detail")).as(call[1] + " " + call[2]).endsWith("not found");
        }
        assertThat(jdbc.queryForObject("select count(*) from assignments where course_id = ?::uuid", Integer.class,
                a.courseId())).isEqualTo(1);
        assertThat(jdbc.queryForObject("select status from submissions where id = ?::uuid", String.class,
                a.submissionId())).isEqualTo("FAILED");

        ResponseEntity<Map> join = rest.exchange("/api/v1/courses/join", HttpMethod.POST,
                entity(b.student(), Map.of("inviteCode", a.inviteCode())), Map.class);
        assertThat(join.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(join.getBody()).containsEntry("detail", "Course not found");
        assertThat(jdbc.queryForObject("select count(*) from course_enrollments where course_id = ?::uuid",
                Integer.class, a.courseId())).isEqualTo(1);
    }

    @Test
    void adminSeesOnlyItsOrganizationsSubmissionsAndReports() {
        Tenant a = tenant();
        Tenant b = tenant();
        // A row that points at a student of another organization must not reveal that student's name.
        UUID strayStudent = UUID.fromString((String) rest.exchange("/api/v1/me", HttpMethod.GET,
                entity(a.student(), null), Map.class).getBody().get("id"));
        UUID organizationB = jdbc.queryForObject("select id from organizations where slug = ?", UUID.class, b.slug());
        String stray = submissions.saveAndFlush(new Submission(organizationB, UUID.fromString(b.assignmentId()),
                strayStudent, Map.of("main.py", "x"), false)).getId().toString();

        List<?> items = (List<?>) rest.exchange("/api/v1/assignments/" + b.assignmentId() + "/submissions",
                HttpMethod.GET, entity(b.admin(), null), Map.class).getBody().get("items");
        Map<Object, Map> byId = new java.util.HashMap<>();
        items.forEach(i -> byId.put(((Map) i).get("submissionId"), (Map) i));
        assertThat(byId.keySet()).containsExactlyInAnyOrder(b.submissionId(), stray);
        assertThat(byId.get(b.submissionId())).containsEntry("studentName", "Student");
        assertThat(byId.get(stray)).containsEntry("studentName", null);

        assertThat(rest.exchange("/api/v1/submissions/" + b.submissionId() + "/report", HttpMethod.GET,
                entity(b.admin(), null), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(rest.exchange("/api/v1/submissions/" + a.submissionId() + "/report", HttpMethod.GET,
                entity(b.admin(), null), Map.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    void organizationLessCallerIsForbidden() {
        Tenant a = tenant();
        String token = Jwts.builder().subject(UUID.randomUUID().toString())
                .claim("email", "owner@example.com").claim("role", "PLATFORM_ADMIN")
                .expiration(new Date(System.currentTimeMillis() + 60_000))
                .signWith(Keys.hmacShaKeyFor(SECRET.getBytes(StandardCharsets.UTF_8))).compact();
        for (String url : List.of("/api/v1/courses", "/api/v1/assignments/" + a.assignmentId(),
                "/api/v1/submissions/" + a.submissionId())) {
            ResponseEntity<Map> response = rest.exchange(url, HttpMethod.GET, entity(token, null), Map.class);
            assertThat(response.getStatusCode()).as(url).isEqualTo(HttpStatus.FORBIDDEN);
            assertThat(response.getBody()).as(url).containsEntry("detail", "Insufficient permissions");
        }
    }

    @Test
    void planLimit() {
        String slug = slug();
        String admin = signup(slug);
        for (int i = 1; i <= 4; i++) {
            assertThat(createCourse(admin).getStatusCode()).isEqualTo(HttpStatus.OK);
        }
        assertPaymentRequired(createCourse(admin), "Plan BASIC allows at most 4 courses");

        jdbc.update("update organizations set plan = 'PRO' where slug = ?", slug);
        for (int i = 5; i <= 15; i++) {
            assertThat(createCourse(admin).getStatusCode()).as("course " + i).isEqualTo(HttpStatus.OK);
        }
        assertPaymentRequired(createCourse(admin), "Plan PRO allows at most 15 courses");
        assertThat(jdbc.queryForObject("select count(*) from courses c join organizations o on o.id = c.organization_id "
                + "where o.slug = ?", Integer.class, slug)).isEqualTo(15);
    }

    private static void assertPaymentRequired(ResponseEntity<Map> response, String detail) {
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.PAYMENT_REQUIRED);
        assertThat(response.getHeaders().getContentType().toString()).startsWith("application/problem+json");
        assertThat(response.getBody()).containsEntry("title", "Payment Required").containsEntry("detail", detail);
    }

    private ResponseEntity<Map> createCourse(String token) {
        return rest.exchange("/api/v1/courses", HttpMethod.POST, entity(token, Map.of("name", "C")), Map.class);
    }

    /** Signs up an organization with an admin, teacher and student, a ready assignment and a graded submission. */
    private Tenant tenant() {
        String slug = slug();
        String admin = signup(slug);
        String teacher = register(slug, "teacher@example.com", "Teacher", "TEACHER");
        String student = register(slug, "student@example.com", "Student", "STUDENT");
        Map course = createCourse(teacher).getBody();
        assertThat(rest.exchange("/api/v1/courses/join", HttpMethod.POST,
                entity(student, Map.of("inviteCode", course.get("inviteCode"))), Map.class).getStatusCode())
                .isEqualTo(HttpStatus.OK);
        String assignmentId = (String) rest.exchange("/api/v1/courses/" + course.get("id") + "/assignments",
                HttpMethod.POST, entity(teacher, Map.of("title", "A")), Map.class).getBody().get("id");
        String url = "/api/v1/assignments/" + assignmentId;
        rest.exchange(url + "/test-cases", HttpMethod.PUT, entity(teacher, List.of(
                Map.of("name", "t", "stdin", "1", "expectedOutput", "1", "hidden", false))), Map.class);
        rest.exchange(url + "/rubric", HttpMethod.PUT, entity(teacher, List.of(
                Map.of("name", "Style", "description", "d", "maxScore", 5))), Map.class);
        String submissionId = (String) rest.exchange(url + "/submissions", HttpMethod.POST, entity(student,
                Map.of("files", List.of(Map.of("path", "main.py", "content", "print(1)")))), Map.class)
                .getBody().get("submissionId");
        reports.save(UUID.fromString(submissionId), jdbc.queryForObject(
                "select organization_id from submissions where id = ?::uuid", UUID.class, submissionId),
                new Report(new BigDecimal("4.00"), 1, 1, List.of(), List.of(), List.of(), "m"));
        jdbc.update("update submissions set status = 'GRADED' where id = ?::uuid", submissionId);
        return new Tenant(slug, admin, teacher, student, (String) course.get("id"), (String) course.get("inviteCode"),
                assignmentId, submissionId);
    }

    private static String slug() {
        return "org-" + UUID.randomUUID().toString().substring(0, 8);
    }

    private String signup(String slug) {
        ResponseEntity<Map> response = rest.postForEntity("/api/v1/organizations", Map.of("organizationName", "Org",
                "slug", slug, "plan", "BASIC", "email", "admin@example.com", "password", "Password123!",
                "fullName", "Admin"), Map.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        return (String) response.getBody().get("accessToken");
    }

    private String register(String slug, String email, String fullName, String role) {
        String teacherCode = jdbc.queryForObject("select teacher_code from organizations where slug = ?", String.class,
                slug);
        ResponseEntity<Map> response = rest.postForEntity("/api/v1/auth/register", Map.of("organization", slug,
                "email", email, "password", "Password123!", "fullName", fullName, "role", role,
                "teacherCode", teacherCode), Map.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        return (String) response.getBody().get("accessToken");
    }

    private HttpEntity<Object> entity(String token, Object body) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(token);
        headers.setContentType(MediaType.APPLICATION_JSON);
        return new HttpEntity<>(body, headers);
    }
}
