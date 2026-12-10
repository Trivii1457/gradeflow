package com.autograder.appapi;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import com.autograder.grading.ReportRepository;
import com.autograder.grading.ReportService;
import com.autograder.shared.contracts.Annotation;
import com.autograder.shared.contracts.Report;
import com.autograder.shared.contracts.RubricScore;
import com.autograder.shared.contracts.TestResult;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.RabbitMQContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestPropertySource(properties = {
        "security.jwt.secret=test-secret-test-secret-test-secret-0123"
})
class ReportApiIntegrationTest {

    @Container @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");

    @Container @ServiceConnection
    static RabbitMQContainer rabbit = new RabbitMQContainer("rabbitmq:3-management-alpine");

    @Container @ServiceConnection(name = "redis")
    static GenericContainer<?> redis = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    @Autowired TestRestTemplate rest;
    @Autowired JdbcTemplate jdbc;
    @Autowired ReportService reports;
    @Autowired StringRedisTemplate redisTemplate;
    @MockitoSpyBean ReportRepository reportRepository;

    private static final Report REPORT = new Report(new BigDecimal("4.20"), 1, 2, List.of(
            new TestResult("visible", false, true, false, 0, "1", "1", "1\n", "", 30),
            new TestResult("secret", true, false, false, 1, "HIDDEN-STDIN", "HIDDEN-EXPECTED", "HIDDEN-STDOUT",
                    "HIDDEN-STDERR", 12)),
            List.of(new RubricScore("Style", 4, 5, "ok")),
            List.of(new Annotation("main.py", 3, "LOGIC_ERROR", "x = 1", "fix")), "deepseek-flash");

    @Test
    void reportBeforeGradedIs409() {
        String[] ctx = course();
        String id = submit(ctx);
        ResponseEntity<Map> inProgress = report(ctx[0], id);
        assertThat(inProgress.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(inProgress.getHeaders().getContentType().toString()).startsWith("application/problem+json");
        assertThat((String) inProgress.getBody().get("detail")).contains("not graded yet");

        setStatus(id, "FAILED");
        ResponseEntity<Map> failed = report(ctx[0], id);
        assertThat(failed.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat((String) failed.getBody().get("detail")).contains("failed").doesNotContain("not graded yet");
    }

    @Test
    void teacherThenStudentGetsRedactedHiddenCases() {
        String[] ctx = course();
        String id = graded(ctx);

        Map full = report(ctx[0], id).getBody();
        assertThat(full).containsEntry("status", "GRADED").containsEntry("finalScore", 4.2)
                .containsEntry("model", "deepseek-flash").containsEntry("submissionId", id);
        Map tests = (Map) full.get("tests");
        assertThat(tests).containsEntry("passed", 1).containsEntry("total", 2);
        Map hidden = (Map) ((List<?>) tests.get("cases")).get(1);
        assertThat(hidden).containsEntry("stdin", "HIDDEN-STDIN").containsEntry("expectedOutput", "HIDDEN-EXPECTED");
        assertThat((List<?>) full.get("rubric")).hasSize(1);
        assertThat((List<?>) full.get("annotations")).hasSize(1);

        ResponseEntity<String> student = rest.exchange("/api/v1/submissions/" + id + "/report", HttpMethod.GET,
                entity(ctx[1]), String.class);
        assertThat(student.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(student.getBody()).doesNotContain("HIDDEN-STDIN", "HIDDEN-EXPECTED", "HIDDEN-STDOUT",
                "HIDDEN-STDERR");
        Map studentHidden = (Map) ((List<?>) ((Map) report(ctx[1], id).getBody().get("tests")).get("cases")).get(1);
        assertThat(studentHidden).containsOnlyKeys("name", "hidden", "passed");
        Map studentVisible = (Map) ((List<?>) ((Map) report(ctx[1], id).getBody().get("tests")).get("cases")).get(0);
        assertThat(studentVisible).containsKeys("stdin", "expectedOutput", "stdout", "stderr", "exitCode");
    }

    @Test
    void studentFirstThenTeacherStillGetsEverything() {
        String[] ctx = course();
        String id = graded(ctx);
        assertThat(report(ctx[1], id).getStatusCode()).isEqualTo(HttpStatus.OK);
        Map hidden = (Map) ((List<?>) ((Map) report(ctx[0], id).getBody().get("tests")).get("cases")).get(1);
        assertThat(hidden).containsEntry("stdin", "HIDDEN-STDIN").containsEntry("stderr", "HIDDEN-STDERR");
    }

    @Test
    void otherStudentGets403EvenWhenCached() {
        String[] ctx = course();
        String id = graded(ctx);
        assertThat(report(ctx[0], id).getStatusCode()).isEqualTo(HttpStatus.OK);
        String other = register("o" + UUID.randomUUID().toString().substring(0, 8) + "@example.com", "STUDENT");
        assertThat(report(other, id).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    }

    @Test
    void secondReadDoesNotHitDatabase() {
        String[] ctx = course();
        String id = graded(ctx);
        assertThat(report(ctx[0], id).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(report(ctx[1], id).getStatusCode()).isEqualTo(HttpStatus.OK);
        verify(reportRepository, times(1)).findById(UUID.fromString(id));
    }

    @Test
    void redisDownStillServesReport() {
        String[] ctx = course();
        String id = graded(ctx);
        redis.getDockerClient().pauseContainerCmd(redis.getContainerId()).exec();
        try {
            long start = System.nanoTime();
            assertThat(report(ctx[0], id).getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(java.time.Duration.ofNanos(System.nanoTime() - start)).isLessThan(java.time.Duration.ofSeconds(5));
            assertThat(rest.getForEntity("/actuator/health", Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        } finally {
            redis.getDockerClient().unpauseContainerCmd(redis.getContainerId()).exec();
        }
    }

    @Test
    void undeserializableCacheEntryIsReadAgainFromDatabase() {
        String[] ctx = course();
        String id = graded(ctx);
        redisTemplate.opsForValue().set("reports::" + id, "not json {");
        assertThat(report(ctx[0], id).getStatusCode()).isEqualTo(HttpStatus.OK);
        verify(reportRepository, times(1)).findById(UUID.fromString(id));
    }

    private String graded(String[] ctx) {
        String id = submit(ctx);
        reports.save(UUID.fromString(id), jdbc.queryForObject("select organization_id from submissions where id = ?::uuid",
                UUID.class, id), REPORT);
        setStatus(id, "GRADED");
        return id;
    }

    private void setStatus(String id, String status) {
        jdbc.update("update submissions set status = ?, updated_at = ? where id = ?::uuid", status,
                Timestamp.from(Instant.now()), id);
    }

    private ResponseEntity<Map> report(String token, String id) {
        return rest.exchange("/api/v1/submissions/" + id + "/report", HttpMethod.GET, entity(token), Map.class);
    }

    private String submit(String[] ctx) {
        return (String) rest.exchange("/api/v1/assignments/" + ctx[2] + "/submissions", HttpMethod.POST,
                entity(ctx[1], Map.of("files", List.of(Map.of("path", "main.py", "content", "print(1)")))),
                Map.class).getBody().get("submissionId");
    }

    private String organization;

    /** Signs up this test's organization once and returns its slug. */
    private String organization() {
        if (organization == null) {
            organization = "org-" + UUID.randomUUID().toString().substring(0, 8);
            assertThat(rest.postForEntity("/api/v1/organizations", Map.of("organizationName", "Org", "slug", organization,
                    "plan", "BASIC", "email", "owner@example.com", "password", "Password123!", "fullName", "Owner"),
                    Map.class).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        }
        return organization;
    }

    private String register(String email, String role) {
        String teacherCode = jdbc.queryForObject("select teacher_code from organizations where slug = ?", String.class,
                organization());
        return (String) rest.postForEntity("/api/v1/auth/register", Map.of("organization", organization, "email", email,
                "password", "Password123!", "fullName", role, "role", role, "teacherCode", teacherCode), Map.class)
                .getBody().get("accessToken");
    }

    private HttpEntity<Object> entity(String token) {
        return entity(token, null);
    }

    private HttpEntity<Object> entity(String token, Object body) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(token);
        headers.setContentType(MediaType.APPLICATION_JSON);
        return new HttpEntity<>(body, headers);
    }

    /** Returns teacherToken, studentToken, assignmentId. */
    private String[] course() {
        String n = UUID.randomUUID().toString().substring(0, 8);
        String teacher = register("t" + n + "@example.com", "TEACHER");
        String student = register("s" + n + "@example.com", "STUDENT");
        Map course = rest.exchange("/api/v1/courses", HttpMethod.POST, entity(teacher, Map.of("name", "C")),
                Map.class).getBody();
        rest.exchange("/api/v1/courses/join", HttpMethod.POST,
                entity(student, Map.of("inviteCode", course.get("inviteCode"))), Map.class);
        Map a = rest.exchange("/api/v1/courses/" + course.get("id") + "/assignments", HttpMethod.POST,
                entity(teacher, Map.of("title", "A")), Map.class).getBody();
        String url = "/api/v1/assignments/" + a.get("id");
        rest.exchange(url + "/test-cases", HttpMethod.PUT, entity(teacher, List.of(
                Map.of("name", "visible", "stdin", "1", "expectedOutput", "1", "hidden", false),
                Map.of("name", "secret", "stdin", "2", "expectedOutput", "2", "hidden", true))), Map.class);
        rest.exchange(url + "/rubric", HttpMethod.PUT, entity(teacher, List.of(
                Map.of("name", "Style", "description", "d", "maxScore", 5))), Map.class);
        return new String[] {teacher, student, (String) a.get("id")};
    }
}
