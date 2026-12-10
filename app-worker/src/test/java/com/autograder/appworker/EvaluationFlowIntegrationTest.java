package com.autograder.appworker;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.autograder.assignments.Assignment;
import com.autograder.assignments.AssignmentRepository;
import com.autograder.grading.ReportRepository;
import com.autograder.grading.ReportService;
import com.autograder.sandbox.SandboxException;
import com.autograder.sandbox.SandboxExecutor;
import com.autograder.sandbox.SandboxResult;
import com.autograder.shared.Queues;
import com.autograder.shared.contracts.AiEvaluationPort;
import com.autograder.shared.contracts.AiReview;
import com.autograder.shared.contracts.Criterion;
import com.autograder.shared.contracts.Report;
import com.autograder.shared.contracts.RubricScore;
import com.autograder.shared.contracts.TestCase;
import com.autograder.submissions.Submission;
import com.autograder.submissions.SubmissionRepository;
import com.autograder.submissions.SubmissionStatus;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.RabbitMQContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Worker side with real Postgres + RabbitMQ: a queued submission flows through the listener and
 * orchestrator to a graded report. Sandbox and AI are stubs, so no Docker-in-Docker and no paid call.
 * Schema is created from the entities (the Flyway migrations live in app-api).
 */
@Testcontainers
@SpringBootTest
@TestPropertySource(properties = {
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "spring.flyway.enabled=false",
        "ai.deepseek.api-key=test-key-not-real", // the real key in ../.env must never be used by tests
        "spring.rabbitmq.listener.simple.concurrency=1", // the tests rely on messages processed in order
        "spring.rabbitmq.listener.simple.retry.initial-interval=100ms"
})
class EvaluationFlowIntegrationTest {

    @Container @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");

    @Container @ServiceConnection
    static RabbitMQContainer rabbit = new RabbitMQContainer("rabbitmq:3-management-alpine");

    static final UUID ORG = UUID.randomUUID();

    static final List<SandboxResult> PASSING = List.of(new SandboxResult(0, "3\n", "", 15, false));

    @MockitoBean SandboxExecutor sandbox;
    @MockitoBean AiEvaluationPort ai;
    @MockitoSpyBean SubmissionRepository submissions;

    @Autowired AssignmentRepository assignments;
    @Autowired ReportService reports;
    @Autowired ReportRepository reportRepository;
    @Autowired RabbitTemplate rabbitTemplate;

    @BeforeEach
    void stubs() {
        when(sandbox.run(any(), any())).thenReturn(List.of(new SandboxResult(0, "3\n", "", 15, false)));
        when(ai.review(any(), any(), any(), any())).thenReturn(
                new AiReview(List.of(new RubricScore("Style", 4, 5, "fine")), List.of(), "stub-model"));
    }

    @Test
    void gradesAndStoresTheReport() {
        UUID id = queueSubmission();
        awaitStatus(id, SubmissionStatus.GRADED);
        Report report = reports.find(id);
        assertThat(report.finalScore()).isEqualByComparingTo("4.70"); // 5 x (0.7 x 1 + 0.3 x 0.8)
        assertThat(report.model()).isEqualTo("stub-model");
        assertThat(report.tests()).hasSize(1);
    }

    @Test
    void redeliveredMessageKeepsOneReport() {
        UUID id = queueSubmission();
        awaitStatus(id, SubmissionStatus.GRADED);
        long before = reportRepository.count();
        send(id);
        UUID marker = queueSubmission(); // one consumer takes messages in order: marker graded => redelivery done
        awaitStatus(marker, SubmissionStatus.GRADED);

        verify(sandbox, times(2)).run(any(), any()); // first + marker: the redelivery skipped the sandbox
        assertThat(reportRepository.count()).isEqualTo(before + 1); // only the marker's
        assertThat(reports.find(id)).isNotNull();
    }

    @Test
    void savingAReportTwiceReplacesIt() {
        UUID id = queueSubmission();
        awaitStatus(id, SubmissionStatus.GRADED);
        Report old = reports.find(id);
        Report replacement = new Report(new BigDecimal("1.00"), 0, 1, old.tests(), old.rubric(), List.of(), "other");
        reports.save(id, ORG, replacement);
        assertThat(reports.find(id).model()).isEqualTo("other");
        assertThat(reportRepository.findById(id)).isPresent();
    }

    @Test
    void failureStoringGradedLeavesNoReport() {
        doThrow(new IllegalStateException("simulated failure")).when(submissions)
                .transition(any(), eq(SubmissionStatus.GRADED), any());

        UUID id = queueSubmission();
        awaitStatus(id, SubmissionStatus.RETRYING);
        assertThat(reportRepository.findById(id)).isEmpty();
    }

    @Test
    void runFailingAfterAnotherGradedLeavesGradedAndItsReport() {
        UUID id = createSubmission();
        AtomicBoolean first = new AtomicBoolean(true); // only this run; the marker gets the normal result
        when(sandbox.run(any(), any())).thenAnswer(call -> {
            if (first.compareAndSet(true, false)) {
                otherWorkerGrades(id);
                throw new SandboxException("docker down");
            }
            return PASSING;
        });
        send(id);
        awaitDrained();

        assertThat(statusOf(id)).isEqualTo(SubmissionStatus.GRADED);
        assertThat(reports.find(id).model()).isEqualTo("other-worker");
    }

    @Test
    void runSucceedingAfterAnotherGradedDoesNotReplaceTheReport() {
        UUID id = createSubmission();
        AtomicBoolean first = new AtomicBoolean(true);
        when(sandbox.run(any(), any())).thenAnswer(call -> {
            if (first.compareAndSet(true, false)) {
                otherWorkerGrades(id);
            }
            return PASSING;
        });
        send(id);
        awaitDrained();

        assertThat(statusOf(id)).isEqualTo(SubmissionStatus.GRADED);
        assertThat(reports.find(id).model()).isEqualTo("other-worker");
    }

    @Test
    void transientFailureIsRetriedAndGraded() {
        AtomicBoolean first = new AtomicBoolean(true);
        when(sandbox.run(any(), any())).thenAnswer(call -> {
            if (first.compareAndSet(true, false)) {
                throw new SandboxException("docker hiccup");
            }
            return PASSING;
        });
        awaitStatus(queueSubmission(), SubmissionStatus.GRADED);
    }

    @Test
    void exhaustedRetriesEndFailedAndInDlq() {
        Map<String, String> files = Map.of("main.py", "print('always-fails-" + UUID.randomUUID() + "')");
        when(sandbox.run(eq(files), any())).thenThrow(new SandboxException("docker down"));
        UUID id = createSubmission(files);
        send(id);

        awaitStatus(id, SubmissionStatus.FAILED);
        assertThat(deadLetters(id.toString())).containsOnlyOnce(id.toString());
        verify(sandbox, times(3)).run(eq(files), any());
    }

    @Test
    void malformedMessageGoesToDlq() {
        rabbitTemplate.convertAndSend(Queues.SUBMISSIONS, "no-es-uuid");
        awaitStatus(queueSubmission(), SubmissionStatus.GRADED); // the next message is still processed
        assertThat(deadLetters("no-es-uuid")).contains("no-es-uuid");
    }

    /** Reads the shared dead-letter queue until the wanted body shows up; other tests may add theirs. */
    private List<String> deadLetters(String wanted) {
        List<String> bodies = new java.util.ArrayList<>();
        await().atMost(Duration.ofSeconds(10)).until(() -> {
            org.springframework.amqp.core.Message m = rabbitTemplate.receive(Queues.SUBMISSIONS_DLQ, 500);
            if (m != null) {
                bodies.add(new String(m.getBody(), java.nio.charset.StandardCharsets.UTF_8));
            }
            return bodies.contains(wanted);
        });
        return bodies;
    }

    /** What a second worker would commit while this run is still in the sandbox. */
    private void otherWorkerGrades(UUID id) {
        submissions.transition(id, SubmissionStatus.GRADED, Instant.now());
        reports.save(id, ORG, new Report(new BigDecimal("2.00"), 0, 1, List.of(), List.of(), List.of(), "other-worker"));
    }

    /** One consumer takes messages in order: once a later submission is graded, earlier ones are done. */
    private void awaitDrained() {
        awaitStatus(queueSubmission(), SubmissionStatus.GRADED);
    }

    private SubmissionStatus statusOf(UUID id) {
        return submissions.findById(id).orElseThrow().getStatus();
    }

    private UUID queueSubmission() {
        UUID id = createSubmission();
        send(id);
        return id;
    }

    private UUID createSubmission() {
        return createSubmission(Map.of("main.py", "print(3)"));
    }

    private UUID createSubmission(Map<String, String> files) {
        UUID assignmentId = UUID.randomUUID();
        Assignment assignment = new Assignment(assignmentId, ORG, null, "demo", "Print 3", "PYTHON", null, Instant.now());
        assignment.getTestCases().add(new TestCase("t", "", "3", false));
        assignment.getRubric().add(new Criterion("Style", "Readable", 5));
        assignments.save(assignment);
        return submissions.save(new Submission(ORG, assignmentId, null, files, false)).getId();
    }

    private void send(UUID id) {
        rabbitTemplate.convertAndSend(Queues.SUBMISSIONS, id.toString());
    }

    private void awaitStatus(UUID id, SubmissionStatus expected) {
        await().atMost(Duration.ofSeconds(15)).untilAsserted(() ->
                assertThat(submissions.findById(id)).get()
                        .extracting(Submission::getStatus).isEqualTo(expected));
    }
}
