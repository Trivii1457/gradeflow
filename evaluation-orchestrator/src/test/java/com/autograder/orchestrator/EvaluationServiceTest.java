package com.autograder.orchestrator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.autograder.aievaluation.AiEvaluationException;
import com.autograder.assignments.Assignment;
import com.autograder.assignments.AssignmentRepository;
import com.autograder.grading.ReportService;
import com.autograder.identity.OrganizationRepository;
import com.autograder.sandbox.SandboxException;
import com.autograder.sandbox.SandboxExecutor;
import com.autograder.sandbox.SandboxResult;
import com.autograder.shared.contracts.AiEvaluationPort;
import com.autograder.shared.contracts.AiReview;
import com.autograder.shared.contracts.Criterion;
import com.autograder.shared.contracts.Report;
import com.autograder.shared.contracts.RubricScore;
import com.autograder.shared.contracts.TestCase;
import com.autograder.submissions.Submission;
import com.autograder.submissions.SubmissionRepository;
import com.autograder.submissions.SubmissionStatus;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class EvaluationServiceTest {

    static final UUID ORG = UUID.randomUUID();

    @Mock SubmissionRepository submissions;
    @Mock AssignmentRepository assignments;
    @Mock SandboxExecutor sandbox;
    @Mock AiEvaluationPort ai;
    @Mock ReportService reports;
    @Mock OrganizationRepository organizations;

    EvaluationService service;
    Assignment assignment;
    Submission submission;
    /** Statuses the repository accepted, in order. */
    List<SubmissionStatus> statuses = new ArrayList<>();
    /** Statuses the repository refuses, as when another worker already finished the submission. */
    Set<SubmissionStatus> refused = new HashSet<>();

    @BeforeEach
    void setUp() {
        service = new EvaluationService(submissions, assignments, organizations, sandbox, ai, reports,
                new TransactionTemplate(mock(PlatformTransactionManager.class)));
        assignment = new Assignment(UUID.randomUUID(), ORG, null, "Sum", "Add two numbers", "PYTHON", null, Instant.now());
        assignment.getTestCases().add(new TestCase("a", "1 2", "3", false));
        assignment.getTestCases().add(new TestCase("b", "2 2", "4", true));
        assignment.getRubric().add(new Criterion("Style", "Readable", 5));
        submission = new Submission(ORG, assignment.getId(), null, Map.of("main.py", "print(1)"), false);
        when(submissions.findById(submission.getId())).thenReturn(Optional.of(submission));
        when(assignments.findById(assignment.getId())).thenReturn(Optional.of(assignment));
        when(submissions.transition(any(), any(), any())).thenAnswer(i -> {
            SubmissionStatus status = i.getArgument(1);
            if (refused.contains(status)) {
                return 0;
            }
            statuses.add(status);
            return 1;
        });
        when(ai.review(any(), any(), any(), any())).thenReturn(
                new AiReview(List.of(new RubricScore("Style", 5, 5, "ok")), List.of(), "model-x"));
    }

    private void sandboxReturns(int exitCode, String out1, String out2) {
        // doReturn: the stub may replace one that throws
        org.mockito.Mockito.doReturn(List.of(new SandboxResult(exitCode, out1, "", 5, false),
                new SandboxResult(exitCode, out2, "", 5, false))).when(sandbox).run(any(), any());
    }

    @Test
    void gradesAndStoresReport() {
        sandboxReturns(0, "3\n", "4\n");

        service.evaluate(submission.getId());

        InOrder order = inOrder(sandbox, ai, reports);
        order.verify(sandbox).run(submission.getFiles(), List.of("1 2", "2 2"));
        order.verify(ai).review(any(), any(), any(), any());
        ArgumentCaptor<Report> report = ArgumentCaptor.forClass(Report.class);
        order.verify(reports).save(eq(submission.getId()), eq(ORG), report.capture());
        assertThat(report.getValue().finalScore()).isEqualByComparingTo("5.00");
        assertThat(report.getValue().tests()).hasSize(2); // hidden cases stay in the stored report
        assertThat(statuses).last().isEqualTo(SubmissionStatus.GRADED);
    }

    @Test
    void visibleCasesRunBeforeHiddenOnes() {
        java.util.Collections.reverse(assignment.getTestCases()); // hidden "b" first
        sandboxReturns(0, "3\n", "4\n");

        service.evaluate(submission.getId());

        org.mockito.Mockito.verify(sandbox).run(submission.getFiles(), List.of("1 2", "2 2"));
        assertThat(statuses).last().isEqualTo(SubmissionStatus.GRADED);
    }

    @Test
    void sendsTitleAndDescriptionAsStatement() {
        sandboxReturns(0, "3", "4");
        service.evaluate(submission.getId());
        verify(ai).review(org.mockito.ArgumentMatchers.eq("Sum\n\nAdd two numbers"), any(), any(), any());
    }

    @Test
    void runningIsSavedBeforeSandboxStarts() {
        when(sandbox.run(any(), any())).thenAnswer(i -> {
            assertThat(statuses).containsExactly(SubmissionStatus.RUNNING);
            return List.of(new SandboxResult(0, "3", "", 1, false), new SandboxResult(0, "4", "", 1, false));
        });
        service.evaluate(submission.getId());
        assertThat(statuses).last().isEqualTo(SubmissionStatus.GRADED);
    }

    @Test
    void studentErrorsStillEndGraded() {
        sandboxReturns(1, "", "");
        service.evaluate(submission.getId());
        assertThat(statuses).last().isEqualTo(SubmissionStatus.GRADED);
        ArgumentCaptor<Report> report = ArgumentCaptor.forClass(Report.class);
        verify(reports).save(any(), any(), report.capture());
        assertThat(report.getValue().testsPassed()).isZero();
    }

    @Test
    void alreadyGradedIsSkipped() {
        refused.add(SubmissionStatus.RUNNING);
        service.evaluate(submission.getId());
        verifyNoInteractions(sandbox, ai, reports);
        assertThat(statuses).isEmpty();
    }

    @Test
    void failedIsSkipped() { // same refusal as GRADED: the update touches neither
        refused.add(SubmissionStatus.RUNNING);
        service.evaluate(submission.getId());
        verifyNoInteractions(sandbox, ai, reports);
        assertThat(statuses).isEmpty();
    }

    @Test
    void runningRowOfADeadWorkerIsProcessedAgain() {
        sandboxReturns(0, "3", "4");
        service.evaluate(submission.getId());
        assertThat(statuses).last().isEqualTo(SubmissionStatus.GRADED);
    }

    @Test
    void failureMarksRetryingAndRethrows() {
        SandboxException sandboxFailure = new SandboxException("docker down");
        when(sandbox.run(any(), any())).thenThrow(sandboxFailure);
        assertThatThrownBy(() -> service.evaluate(submission.getId())).isSameAs(sandboxFailure);
        assertThat(statuses).last().isEqualTo(SubmissionStatus.RETRYING);

        statuses.clear();
        sandboxReturns(0, "3", "4");
        AiEvaluationException aiFailure = new AiEvaluationException("bad json");
        org.mockito.Mockito.doThrow(aiFailure).when(ai).review(any(), any(), any(), any());
        assertThatThrownBy(() -> service.evaluate(submission.getId())).isSameAs(aiFailure);
        assertThat(statuses).last().isEqualTo(SubmissionStatus.RETRYING);
        verify(reports, never()).save(any(), any(), any());
    }

    @Test
    void anyRuntimeExceptionMarksRetrying() {
        sandboxReturns(0, "3", "4");
        org.mockito.Mockito.doThrow(new IllegalStateException("db")).when(reports).save(any(), any(), any());
        assertThatThrownBy(() -> service.evaluate(submission.getId())).isInstanceOf(IllegalStateException.class);
        assertThat(statuses).last().isEqualTo(SubmissionStatus.RETRYING);
    }

    @Test
    void assignmentNoLongerReadyMarksFailedWithoutRethrow() {
        assignment.getTestCases().clear();
        service.evaluate(submission.getId());
        assertThat(statuses).last().isEqualTo(SubmissionStatus.FAILED);
        verifyNoInteractions(sandbox, ai, reports);
    }

    @Test
    void missingAssignmentMarksFailedWithoutRethrow() {
        when(assignments.findById(assignment.getId())).thenReturn(Optional.empty());
        service.evaluate(submission.getId());
        assertThat(statuses).last().isEqualTo(SubmissionStatus.FAILED);
        verifyNoInteractions(sandbox, ai, reports);
    }

    @Test
    void suspendedOrganizationMarksFailedWithoutSandboxOrAi() {
        when(organizations.existsByIdAndActiveFalse(ORG)).thenReturn(true);
        service.evaluate(submission.getId());
        assertThat(statuses).containsExactly(SubmissionStatus.FAILED);
        verifyNoInteractions(sandbox, ai, reports);
    }

    @Test
    void failureToMarkRetryingKeepsTheOriginalException() {
        SandboxException original = new SandboxException("docker down");
        when(sandbox.run(any(), any())).thenThrow(original);
        IllegalStateException marking = new IllegalStateException("db down");
        when(submissions.transition(any(), org.mockito.ArgumentMatchers.eq(SubmissionStatus.RETRYING), any()))
                .thenThrow(marking);
        assertThatThrownBy(() -> service.evaluate(submission.getId())).isSameAs(original)
                .hasSuppressedException(marking);
    }

    @Test
    void gradedRefusedMeansAnotherWorkerFinishedFirstAndNoReportIsStored() {
        sandboxReturns(0, "3", "4");
        refused.add(SubmissionStatus.GRADED);
        service.evaluate(submission.getId());
        verify(reports, never()).save(any(), any(), any());
    }

    @Test
    void retryingRefusedIsNotAnError() {
        when(sandbox.run(any(), any())).thenThrow(new SandboxException("docker down"));
        refused.add(SubmissionStatus.RETRYING);
        assertThatThrownBy(() -> service.evaluate(submission.getId())).isInstanceOf(SandboxException.class);
    }
}
