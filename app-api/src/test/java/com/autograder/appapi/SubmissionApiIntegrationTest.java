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
        "submissions.max-in-progress-per-organization=3"
})
class SubmissionApiIntegrationTest {

    @Container @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");

    @Container @ServiceConnection
    static RabbitMQContainer rabbit = new RabbitMQContainer("rabbitmq:3-management-alpine");

    @Autowired TestRestTemplate rest;

    @Test
    void authenticatedStudentSubmitsAndReadsOwnSubmission() {
        String[] ctx = courseWithTestCases();
        String studentToken = ctx[1];
        String assignmentId = ctx[2];

        ResponseEntity<Map> post = rest.exchange("/api/v1/assignments/" + assignmentId + "/submissions",
                HttpMethod.POST, entity(studentToken, files(Map.of("main.py", "print('hi')"))), Map.class);
        assertThat(post.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        String submissionId = (String) post.getBody().get("submissionId");

        ResponseEntity<Map> get = rest.exchange("/api/v1/submissions/" + submissionId,
                HttpMethod.GET, entity(studentToken, null), Map.class);
        assertThat(get.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(get.getBody().get("status")).isEqualTo("QUEUED");
        assertThat((Map) get.getBody().get("files")).containsEntry("main.py", "print('hi')");
        assertThat(get.getBody()).containsKeys("createdAt", "updatedAt");
    }

    @Test
    void duplicatePathsAreRejected() {
        String[] ctx = courseWithTestCases();
        ResponseEntity<Map> post = rest.exchange("/api/v1/assignments/" + ctx[2] + "/submissions",
                HttpMethod.POST, entity(ctx[1], Map.of("files", java.util.List.of(
                        Map.of("path", "main.py", "content", "a"), Map.of("path", "main.py", "content", "b")))),
                Map.class);
        assertThat(post.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    void teacherListsAllAndStudentOnlyOwn() {
        String[] ctx = courseWithTestCases();
        String student2 = register("s2" + java.util.UUID.randomUUID().toString().substring(0, 8) + "@example.com",
                "Student Two", "STUDENT");
        rest.exchange("/api/v1/courses/join", HttpMethod.POST, entity(student2, Map.of("inviteCode", ctx[3])), Map.class);
        String url = "/api/v1/assignments/" + ctx[2] + "/submissions";
        for (String token : new String[] {ctx[1], student2}) {
            assertThat(rest.exchange(url, HttpMethod.POST, entity(token, files(Map.of("main.py", "print(1)"))),
                    Map.class).getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        }
        // A second one while the first is still queued is a conflict.
        assertThat(rest.exchange(url, HttpMethod.POST, entity(ctx[1], files(Map.of("main.py", "print(2)"))),
                Map.class).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);

        Map all = rest.exchange(url + "?page=0&size=20", HttpMethod.GET, entity(ctx[0], null), Map.class).getBody();
        assertThat((java.util.List<?>) all.get("items")).hasSize(2);
        assertThat(all).containsEntry("total", 2).containsEntry("size", 20);
        Map first = (Map) ((java.util.List<?>) all.get("items")).get(0);
        assertThat(first).containsKeys("submissionId", "studentId", "studentName", "status", "createdAt", "updatedAt")
                .doesNotContainKey("files");
        assertThat(first.get("studentName")).isIn("Student", "Student Two");

        Map own = rest.exchange(url, HttpMethod.GET, entity(ctx[1], null), Map.class).getBody();
        assertThat((java.util.List<?>) own.get("items")).hasSize(1);
        assertThat(rest.exchange(url + "?size=101", HttpMethod.GET, entity(ctx[0], null), Map.class)
                .getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(rest.exchange(url + "?page=-1", HttpMethod.GET, entity(ctx[0], null), Map.class)
                .getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Autowired com.autograder.submissions.SubmissionRepository submissionRepository;

    @Test
    void adminSecondSubmissionOnSameAssignmentIsConflict() {
        String[] ctx = courseWithTestCases();
        String url = "/api/v1/assignments/" + ctx[2] + "/submissions";
        ResponseEntity<Map> first = rest.exchange(url, HttpMethod.POST, entity(adminToken, files(Map.of("main.py", "x"))),
                Map.class);
        assertThat(first.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        assertThat(isLimited(java.util.UUID.fromString((String) first.getBody().get("submissionId")))).isTrue();
        ResponseEntity<Map> second = rest.exchange(url, HttpMethod.POST,
                entity(adminToken, files(Map.of("main.py", "y"))), Map.class);
        assertThat(second.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(second.getBody()).containsEntry("detail", "You already have a submission in progress for this assignment");
    }

    @Test
    void organizationAtTheInProgressCapGets429() {
        String[] ctx = courseWithTestCases();
        java.util.UUID assignmentId = java.util.UUID.fromString(ctx[2]);
        java.util.UUID organization = jdbc.queryForObject("select organization_id from assignments where id = ?",
                java.util.UUID.class, assignmentId);
        for (int i = 0; i < 3; i++) { // the cap is 3 in this class
            submissionRepository.saveAndFlush(new com.autograder.submissions.Submission(organization, assignmentId,
                    null, Map.of("main.py", "x"), false));
        }
        ResponseEntity<Map> post = rest.exchange("/api/v1/assignments/" + ctx[2] + "/submissions", HttpMethod.POST,
                entity(ctx[1], files(Map.of("main.py", "print(1)"))), Map.class);
        assertThat(post.getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertThat(post.getBody()).containsEntry("detail",
                "Your organization has too many submissions being evaluated; try again in a few minutes");
    }

    @Test
    void databaseLimitsOnlyLimitedRowsToOneInProgress() {
        String[] ctx = courseWithTestCases();
        java.util.UUID assignmentId = java.util.UUID.fromString(ctx[2]);
        String url = "/api/v1/assignments/" + ctx[2] + "/submissions";
        String id = (String) rest.exchange(url, HttpMethod.POST, entity(ctx[1], files(Map.of("main.py", "x"))),
                Map.class).getBody().get("submissionId");
        com.autograder.submissions.Submission viaApi = submissionRepository.findById(java.util.UUID.fromString(id)).get();
        assertThat(isLimited(viaApi.getId())).isTrue();

        // The exists check is bypassed here: only the index can reject the second row.
        java.util.UUID student = viaApi.getStudentId();
        java.util.UUID organization = viaApi.getOrganizationId();
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> submissionRepository.saveAndFlush(
                new com.autograder.submissions.Submission(organization, assignmentId, student, Map.of("main.py", "y"), true)))
                .hasMessageContaining("uq_submissions_in_progress");

        // Older admin rows were saved with limited=false and stay outside the index: two QUEUED ones are accepted.
        for (int i = 0; i < 2; i++) {
            submissionRepository.saveAndFlush(new com.autograder.submissions.Submission(
                    organization, assignmentId, student, Map.of("main.py", "z"), false));
        }
    }

    @Autowired org.springframework.jdbc.core.JdbcTemplate jdbc;

    @org.springframework.test.context.bean.override.mockito.MockitoSpyBean
    org.springframework.amqp.rabbit.core.RabbitTemplate rabbitTemplate;

    @Test
    void teacherRequeuesFailedSubmission() {
        String[] ctx = courseWithTestCases();
        String id = submit(ctx);
        setStatus(id, "FAILED", java.time.Instant.now());
        ResponseEntity<Map> response = retry(ctx[0], id);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        assertThat(response.getBody()).containsEntry("submissionId", id).containsEntry("status", "QUEUED");
        assertThat(statusOf(id)).isEqualTo("QUEUED");
    }

    @Test
    void studentCannotRequeue() {
        String[] ctx = courseWithTestCases();
        String id = submit(ctx);
        setStatus(id, "FAILED", java.time.Instant.now());
        assertThat(retry(ctx[1], id).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(statusOf(id)).isEqualTo("FAILED");
    }

    @Test
    void otherTeacherCannotRequeueAndMissingIsNotFound() {
        String[] ctx = courseWithTestCases();
        String id = submit(ctx);
        setStatus(id, "FAILED", java.time.Instant.now());
        String other = register("o" + java.util.UUID.randomUUID().toString().substring(0, 8) + "@example.com",
                "Other", "TEACHER");
        assertThat(retry(other, id).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(retry(ctx[0], java.util.UUID.randomUUID().toString()).getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    void gradedSubmissionCannotBeRequeued() {
        String[] ctx = courseWithTestCases();
        String id = submit(ctx);
        setStatus(id, "GRADED", java.time.Instant.now());
        assertThat(retry(ctx[0], id).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(statusOf(id)).isEqualTo("GRADED");
    }

    @Test
    void onlyStaleRunningOrRetryingCanBeRequeued() {
        String[] ctx = courseWithTestCases();
        String id = submit(ctx);
        for (String status : new String[] {"RUNNING", "RETRYING"}) {
            setStatus(id, status, java.time.Instant.now().minusSeconds(5 * 60));
            assertThat(retry(ctx[0], id).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
            assertThat(statusOf(id)).isEqualTo(status);
            setStatus(id, status, java.time.Instant.now().minusSeconds(16 * 60));
            assertThat(retry(ctx[0], id).getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
            assertThat(statusOf(id)).isEqualTo("QUEUED");
        }
    }

    @Test
    void requeuingFailedWhileStudentHasNewerInProgressIsConflict() {
        String[] ctx = courseWithTestCases();
        String old = submit(ctx);
        setStatus(old, "FAILED", java.time.Instant.now());
        submit(ctx); // allowed now: the first one is no longer in progress
        ResponseEntity<Map> response = retry(ctx[0], old);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat((String) response.getBody().get("detail")).contains("newer submission in progress");
        assertThat(statusOf(old)).isEqualTo("FAILED");
    }

    @Test
    void publishFailureIs503AndStudentCanSubmitAgain() {
        String[] ctx = courseWithTestCases();
        org.mockito.Mockito.doThrow(new org.springframework.amqp.AmqpIOException(new java.io.IOException("down")))
                .doCallRealMethod().when(rabbitTemplate)
                .convertAndSend(org.mockito.ArgumentMatchers.eq(com.autograder.shared.Queues.SUBMISSIONS),
                        org.mockito.ArgumentMatchers.any(Object.class));
        String url = "/api/v1/assignments/" + ctx[2] + "/submissions";
        ResponseEntity<Map> failed = rest.exchange(url, HttpMethod.POST,
                entity(ctx[1], files(Map.of("main.py", "print(1)"))), Map.class);
        assertThat(failed.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(failed.getHeaders().getContentType().toString()).startsWith("application/problem+json");
        assertThat((String) failed.getBody().get("detail")).contains("try again");
        assertThat(jdbc.queryForObject("select count(*) from submissions where assignment_id = ?::uuid "
                + "and status = 'FAILED'", Integer.class, ctx[2])).isEqualTo(1);

        assertThat(rest.exchange(url, HttpMethod.POST, entity(ctx[1], files(Map.of("main.py", "print(1)"))),
                Map.class).getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
    }

    @Autowired com.autograder.grading.ReportService reportService;

    @org.springframework.test.context.bean.override.mockito.MockitoSpyBean
    com.autograder.grading.ReportRepository reportRepository;

    @Test
    void listShowsFinalScoreOnlyForGradedSubmissions() {
        String[] ctx = courseWithTestCases();
        String url = "/api/v1/assignments/" + ctx[2] + "/submissions";
        String graded = submit(ctx);
        reportService.save(java.util.UUID.fromString(graded), jdbc.queryForObject(
                "select organization_id from submissions where id = ?::uuid", java.util.UUID.class, graded),
                new com.autograder.shared.contracts.Report(
                new java.math.BigDecimal("4.25"), 1, 1, java.util.List.of(), java.util.List.of(),
                java.util.List.of(), "m"));
        setStatus(graded, "GRADED", java.time.Instant.now());
        String queued = submit(ctx);

        for (String token : new String[] {ctx[0], ctx[1]}) {
            java.util.List<?> items = (java.util.List<?>) rest.exchange(url, HttpMethod.GET, entity(token, null),
                    Map.class).getBody().get("items");
            Map byId = items.stream().collect(java.util.stream.Collectors.toMap(i -> ((Map) i).get("submissionId"),
                    i -> i));
            assertThat(((Map) byId.get(graded)).get("finalScore")).isEqualTo(4.25);
            assertThat((Map) byId.get(queued)).containsKey("finalScore").containsEntry("finalScore", null);
        }
        // An empty page must not fail nor query the reports.
        org.mockito.Mockito.clearInvocations(reportRepository);
        assertThat(rest.exchange(url + "?page=5", HttpMethod.GET, entity(ctx[0], null), Map.class).getStatusCode())
                .isEqualTo(HttpStatus.OK);
        org.mockito.Mockito.verify(reportRepository, org.mockito.Mockito.never()).scores(
                org.mockito.ArgumentMatchers.anyCollection());
    }

    @Test
    void listIsSortedByCreatedAtDescendingThenId() {
        String[] ctx = courseWithTestCases();
        java.util.UUID assignmentId = java.util.UUID.fromString(ctx[2]);
        java.util.UUID student = java.util.UUID.fromString((String) ((Map) rest.exchange("/api/v1/me",
                HttpMethod.GET, entity(ctx[1], null), Map.class).getBody()).get("id"));
        java.util.UUID organization = jdbc.queryForObject("select organization_id from assignments where id = ?",
                java.util.UUID.class, assignmentId);
        java.time.Instant base = java.time.Instant.now().minusSeconds(100);
        // Ten rows tie on created_at and are inserted in descending id order, so only the id tiebreaker can
        // put them in ascending order.
        java.util.List<com.autograder.submissions.Submission> tied = new java.util.ArrayList<>();
        for (int i = 0; i < 10; i++) {
            tied.add(new com.autograder.submissions.Submission(organization, assignmentId, student,
                    Map.of("main.py", "x"), false));
        }
        tied.sort(java.util.Comparator.comparing((com.autograder.submissions.Submission r) -> r.getId().toString())
                .reversed());
        java.util.List<String> expected = new java.util.ArrayList<>();
        for (var row : tied) {
            submissionRepository.saveAndFlush(row);
            jdbc.update("update submissions set created_at = ? where id = ?", java.sql.Timestamp.from(base),
                    row.getId());
            expected.add(0, row.getId().toString());
        }
        var newest = submissionRepository.saveAndFlush(new com.autograder.submissions.Submission(
                organization, assignmentId, student, Map.of("main.py", "x"), false));
        expected.add(0, newest.getId().toString());
        java.util.List<String> actual = ((java.util.List<?>) rest.exchange("/api/v1/assignments/" + ctx[2]
                + "/submissions", HttpMethod.GET, entity(ctx[0], null), Map.class).getBody().get("items")).stream()
                .map(i -> (String) ((Map) i).get("submissionId")).toList();
        assertThat(actual).isEqualTo(expected);
    }

    @Test
    void retryPublishFailureIs503AndStaysFailed() {
        String[] ctx = courseWithTestCases();
        String id = submit(ctx);
        setStatus(id, "FAILED", java.time.Instant.now());
        org.mockito.Mockito.doThrow(new org.springframework.amqp.AmqpIOException(new java.io.IOException("down")))
                .when(rabbitTemplate).convertAndSend(
                        org.mockito.ArgumentMatchers.eq(com.autograder.shared.Queues.SUBMISSIONS),
                        org.mockito.ArgumentMatchers.any(Object.class));
        ResponseEntity<Map> response = retry(ctx[0], id);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(response.getHeaders().getContentType().toString()).startsWith("application/problem+json");
        assertThat(statusOf(id)).isEqualTo("FAILED");
    }

    private String submit(String[] ctx) {
        return (String) rest.exchange("/api/v1/assignments/" + ctx[2] + "/submissions", HttpMethod.POST,
                entity(ctx[1], files(Map.of("main.py", "print(1)"))), Map.class).getBody().get("submissionId");
    }

    private ResponseEntity<Map> retry(String token, String id) {
        return rest.exchange("/api/v1/submissions/" + id + "/retry", HttpMethod.POST, entity(token, null), Map.class);
    }

    private void setStatus(String id, String status, java.time.Instant updatedAt) {
        jdbc.update("update submissions set status = ?, updated_at = ? where id = ?::uuid", status,
                java.sql.Timestamp.from(updatedAt), id);
    }

    private String statusOf(String id) {
        return jdbc.queryForObject("select status from submissions where id = ?::uuid", String.class, id);
    }

    private boolean isLimited(java.util.UUID id) {
        return Boolean.TRUE.equals(jdbc.queryForObject("select limited from submissions where id = ?",
                Boolean.class, id));
    }

    private static Map<String, Object> files(Map<String, String> files) {
        return Map.of("files", files.entrySet().stream()
                .map(e -> Map.of("path", e.getKey(), "content", e.getValue())).toList());
    }

    @Test
    void unauthenticatedSubmissionIsRejected() {
        ResponseEntity<Map> response = rest.postForEntity(
                "/api/v1/assignments/11111111-1111-1111-1111-111111111111/submissions",
                Map.of("files", java.util.List.of(Map.of("path", "main.py", "content", "print('hi')"))), Map.class);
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
                Map.of("organization", organization(), "email", "short@example.com", "password", "1234567",
                        "fullName", "Short", "role", "STUDENT"),
                Map.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat((String) response.getBody().get("detail")).contains("password");
    }

    @Test
    void validationTextsIgnoreAcceptLanguage() {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set(HttpHeaders.ACCEPT_LANGUAGE, "es-CO,es;q=0.9");
        Map body = rest.exchange("/api/v1/auth/register", HttpMethod.POST, new HttpEntity<>(Map.of("organization", organization(),
                "email", "es@example.com", "password", "short", "fullName", "Es", "role", "STUDENT"), headers), Map.class).getBody();
        assertThat(body).containsEntry("detail", "password: size must be between 8 and 72");
    }

    @Test
    void valuesThatDoNotFitAre400() {
        String[] ctx = courseWithTestCases();
        String tooLong = "x".repeat(256);
        Map<String, Object> user = Map.of("organization", organization(), "email", "fit@example.com", "password", "password123", "fullName", "F", "role", "STUDENT");
        Map<String, Object> longPassword = new java.util.HashMap<>(user);
        longPassword.put("password", "ñ".repeat(40)); // 40 characters, 80 bytes
        Map<String, Object> longName = new java.util.HashMap<>(user);
        longName.put("fullName", tooLong);
        assertStatus(HttpMethod.POST, "/api/v1/auth/register", null, longPassword);
        assertStatus(HttpMethod.POST, "/api/v1/auth/register", null, longName);
        assertStatus(HttpMethod.POST, "/api/v1/courses", ctx[0], Map.of("name", tooLong));
        String courseId = jdbc.queryForObject("select course_id::text from assignments where id = ?::uuid", String.class, ctx[2]);
        assertStatus(HttpMethod.POST, "/api/v1/courses/" + courseId + "/assignments", ctx[0], Map.of("title", tooLong));
        assertStatus(HttpMethod.PUT, "/api/v1/assignments/" + ctx[2] + "/rubric", ctx[0],
                java.util.List.of(Map.of("name", "Clarity", "description", "", "maxScore", 2.5)));
    }

    private void assertStatus(HttpMethod method, String url, String token, Object body) {
        assertThat(rest.exchange(url, method, entity(token, body), Map.class).getStatusCode())
                .as(url).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    void teacherWithoutCodeIsForbidden() {
        ResponseEntity<Map> response = rest.postForEntity("/api/v1/auth/register",
                Map.of("organization", organization(), "email", "nocode@example.com", "password", "Password123!",
                        "fullName", "T", "role", "TEACHER"),
                Map.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    }

    @Test
    void meReturnsTokenIdentity() {
        ResponseEntity<Map> registered = rest.postForEntity("/api/v1/auth/register",
                Map.of("organization", organization(), "email", "me@example.com", "password", "Password123!",
                        "fullName", "Me", "role", "STUDENT"),
                Map.class);
        String token = (String) registered.getBody().get("accessToken");
        String id = (String) ((Map) registered.getBody().get("user")).get("id");
        ResponseEntity<Map> response = rest.exchange("/api/v1/me", HttpMethod.GET, entity(token, null), Map.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).containsEntry("email", "me@example.com").containsEntry("role", "STUDENT")
                .containsEntry("id", id).containsEntry("organizationSlug", organization()).hasSize(5);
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

    private String organization;
    private String adminToken;

    /** Signs up this test's organization once and returns its slug. */
    private String organization() {
        if (organization == null) {
            organization = "org-" + java.util.UUID.randomUUID().toString().substring(0, 8);
            ResponseEntity<Map> signup = rest.postForEntity("/api/v1/organizations", Map.of("organizationName", "Org",
                    "slug", organization, "plan", "BASIC", "email", "owner@example.com", "password", "Password123!",
                    "fullName", "Owner"), Map.class);
            assertThat(signup.getStatusCode()).isEqualTo(HttpStatus.CREATED);
            adminToken = (String) signup.getBody().get("accessToken");
        }
        return organization;
    }

    private String register(String email, String fullName, String role) {
        String teacherCode = jdbc.queryForObject("select teacher_code from organizations where slug = ?", String.class,
                organization());
        ResponseEntity<Map> response = rest.postForEntity("/api/v1/auth/register",
                Map.of("organization", organization, "email", email, "password", "Password123!", "fullName", fullName,
                        "role", role, "teacherCode", teacherCode), Map.class);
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

    /** Returns teacherToken, studentToken, assignmentId, inviteCode. */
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
        return new String[] {teacher, student, (String) a.get("id"), (String) course.get("inviteCode")};
    }
}
