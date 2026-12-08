package com.autograder.appapi;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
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
import org.springframework.test.context.TestPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.RabbitMQContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/** Authenticated course, enrollment, assignment and submission flow. */
@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestPropertySource(properties = {
        "security.jwt.secret=test-secret-test-secret-test-secret-0123",
        "security.teacher-signup-code=test-code"
})
class SubmissionApiIntegrationTest {

    @Container @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");

    @Container @ServiceConnection
    static RabbitMQContainer rabbit = new RabbitMQContainer("rabbitmq:3-management-alpine");

    @Autowired TestRestTemplate rest;

    @Test
    void authenticatedStudentSubmitsAndReadsOwnSubmission() {
        String teacherToken = register("teacher@example.com", "Teacher One", "TEACHER");
        ResponseEntity<Map> course = rest.exchange("/api/v1/courses", HttpMethod.POST,
                entity(teacherToken, Map.of("name", "Algorithms", "description", "Core")), Map.class);
        assertThat(course.getStatusCode()).isEqualTo(HttpStatus.OK);
        String inviteCode = (String) course.getBody().get("inviteCode");
        String courseId = (String) course.getBody().get("id");

        String studentToken = register("student@example.com", "Student One", "STUDENT");
        ResponseEntity<Map> joined = rest.exchange("/api/v1/courses/join", HttpMethod.POST,
                entity(studentToken, Map.of("inviteCode", inviteCode)), Map.class);
        assertThat(joined.getStatusCode()).isEqualTo(HttpStatus.OK);

        ResponseEntity<Map> assignment = rest.exchange("/api/v1/courses/" + courseId + "/assignments",
                HttpMethod.POST, entity(teacherToken, Map.of("title", "Exercise 1", "language", "PYTHON")), Map.class);
        assertThat(assignment.getStatusCode()).isEqualTo(HttpStatus.OK);
        String assignmentId = (String) assignment.getBody().get("id");

        ResponseEntity<Map> post = rest.exchange("/api/v1/assignments/" + assignmentId + "/submissions",
                HttpMethod.POST, entity(studentToken, Map.of("sourceCode", "print('hi')")), Map.class);
        assertThat(post.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        String submissionId = (String) post.getBody().get("submissionId");

        ResponseEntity<Map> get = rest.exchange("/api/v1/submissions/" + submissionId,
                HttpMethod.GET, entity(studentToken, null), Map.class);
        assertThat(get.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(get.getBody().get("status")).isEqualTo("QUEUED");
    }

    @Test
    void unauthenticatedSubmissionIsRejected() {
        ResponseEntity<Map> response = rest.postForEntity(
                "/api/v1/assignments/11111111-1111-1111-1111-111111111111/submissions",
                Map.of("sourceCode", "print('hi')"), Map.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(response.getBody().get("detail")).isEqualTo("Authentication required");
    }

    @Test
    void malformedJsonIsA400Problem() {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<Map> response = rest.postForEntity("/api/v1/auth/login",
                new HttpEntity<>("{", headers), Map.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(response.getHeaders().getContentType().toString()).startsWith("application/problem+json");
    }

    @Test
    void invalidUuidIsA400Problem() {
        String token = register("uuid@example.com", "Uuid", "STUDENT");
        ResponseEntity<Map> response = rest.exchange("/api/v1/submissions/not-a-uuid", HttpMethod.GET,
                entity(token, null), Map.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(response.getHeaders().getContentType().toString()).startsWith("application/problem+json");
    }

    @Test
    void missingTokenIsA401Problem() {
        ResponseEntity<Map> response = rest.getForEntity("/api/v1/courses", Map.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(response.getHeaders().getContentType().toString()).startsWith("application/problem+json");
        assertThat(response.getBody().get("detail")).isEqualTo("Authentication required");
    }

    @Test
    void shortPasswordIsRejected() {
        ResponseEntity<Map> response = rest.postForEntity("/api/v1/auth/register",
                Map.of("email", "short@example.com", "password", "1234567", "fullName", "Short", "role", "STUDENT"),
                Map.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat((String) response.getBody().get("detail")).contains("password");
    }

    @Test
    void teacherWithoutCodeIsForbidden() {
        ResponseEntity<Map> response = rest.postForEntity("/api/v1/auth/register",
                Map.of("email", "nocode@example.com", "password", "Password123!", "fullName", "T", "role", "TEACHER"),
                Map.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    }

    @Test
    void meReturnsTokenIdentity() {
        ResponseEntity<Map> registered = rest.postForEntity("/api/v1/auth/register",
                Map.of("email", "me@example.com", "password", "Password123!", "fullName", "Me", "role", "STUDENT"),
                Map.class);
        String token = (String) registered.getBody().get("accessToken");
        String id = (String) ((Map) registered.getBody().get("user")).get("id");
        ResponseEntity<Map> response = rest.exchange("/api/v1/me", HttpMethod.GET, entity(token, null), Map.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).containsEntry("email", "me@example.com").containsEntry("role", "STUDENT")
                .containsEntry("id", id).hasSize(3);
    }

    @Test
    void allowedOriginPassesPreflight() {
        assertThat(preflight("http://localhost:3000").getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    void unknownOriginFailsPreflight() {
        ResponseEntity<String> response = preflight("https://evil.example");
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(response.getHeaders().getAccessControlAllowOrigin()).isNull();
    }

    private ResponseEntity<String> preflight(String origin) {
        HttpHeaders headers = new HttpHeaders();
        headers.set(HttpHeaders.ORIGIN, origin);
        headers.set(HttpHeaders.ACCESS_CONTROL_REQUEST_METHOD, "GET");
        return rest.exchange("/api/v1/courses", HttpMethod.OPTIONS, new HttpEntity<>(headers), String.class);
    }

    private String register(String email, String fullName, String role) {
        ResponseEntity<Map> response = rest.postForEntity("/api/v1/auth/register",
                Map.of("email", email, "password", "Password123!", "fullName", fullName, "role", role,
                        "teacherCode", "test-code"), Map.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        return (String) response.getBody().get("accessToken");
    }

    private HttpEntity<Object> entity(String token, Object body) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(token);
        headers.setContentType(org.springframework.http.MediaType.APPLICATION_JSON);
        return new HttpEntity<>(body, headers);
    }

    @Test
    void studentSeesOnlyVisibleTestCases() {
        String[] ctx = courseWithTestCases();
        ResponseEntity<Map> r = rest.exchange("/api/v1/assignments/" + ctx[2], HttpMethod.GET,
                entity(ctx[1], null), Map.class);
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat((java.util.List<?>) r.getBody().get("testCases")).hasSize(1);
        assertThat((java.util.List<?>) r.getBody().get("rubric")).hasSize(1);
        assertThat(r.getBody().get("ready")).isEqualTo(true);
    }

    @Test
    void teacherSeesAllTestCases() {
        String[] ctx = courseWithTestCases();
        ResponseEntity<Map> r = rest.exchange("/api/v1/assignments/" + ctx[2], HttpMethod.GET,
                entity(ctx[0], null), Map.class);
        assertThat((java.util.List<?>) r.getBody().get("testCases")).hasSize(2);
        assertThat(r.getBody().get("testsWeight")).isEqualTo(70);
    }

    /** Returns teacherToken, studentToken, assignmentId. */
    private String[] courseWithTestCases() {
        String n = java.util.UUID.randomUUID().toString().substring(0, 8);
        String teacher = register("t" + n + "@example.com", "Teacher", "TEACHER");
        String student = register("s" + n + "@example.com", "Student", "STUDENT");
        Map course = rest.exchange("/api/v1/courses", HttpMethod.POST,
                entity(teacher, Map.of("name", "C")), Map.class).getBody();
        rest.exchange("/api/v1/courses/join", HttpMethod.POST,
                entity(student, Map.of("inviteCode", course.get("inviteCode"))), Map.class);
        Map a = rest.exchange("/api/v1/courses/" + course.get("id") + "/assignments", HttpMethod.POST,
                entity(teacher, Map.of("title", "A")), Map.class).getBody();
        String url = "/api/v1/assignments/" + a.get("id");
        assertThat(rest.exchange(url + "/test-cases", HttpMethod.PUT, entity(teacher, java.util.List.of(
                Map.of("name", "visible", "stdin", "1", "expectedOutput", "1", "hidden", false),
                Map.of("name", "secret", "stdin", "2", "expectedOutput", "2", "hidden", true))),
                Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(rest.exchange(url + "/rubric", HttpMethod.PUT, entity(teacher, java.util.List.of(
                Map.of("name", "Style", "description", "d", "maxScore", 5))),
                Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        return new String[] {teacher, student, (String) a.get("id")};
    }
}
