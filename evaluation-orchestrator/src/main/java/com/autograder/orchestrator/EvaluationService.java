package com.autograder.orchestrator;

import com.autograder.assignments.Assignment;
import com.autograder.assignments.AssignmentRepository;
import com.autograder.grading.Grader;
import com.autograder.grading.ReportService;
import com.autograder.identity.OrganizationRepository;
import com.autograder.sandbox.SandboxExecutor;
import com.autograder.sandbox.SandboxResult;
import com.autograder.shared.contracts.AiEvaluationPort;
import com.autograder.shared.contracts.AiReview;
import com.autograder.shared.contracts.Report;
import com.autograder.shared.contracts.TestCase;
import com.autograder.shared.contracts.TestResult;
import com.autograder.submissions.Submission;
import com.autograder.submissions.SubmissionRepository;
import com.autograder.submissions.SubmissionStatus;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/** Worker-side flow: run the test cases, ask the AI for the rubric, grade and store one report. */
@Service
public class EvaluationService {

    private static final Logger log = LoggerFactory.getLogger(EvaluationService.class);

    private final SubmissionRepository submissions;
    private final AssignmentRepository assignments;
    private final OrganizationRepository organizations;
    private final SandboxExecutor sandbox;
    private final AiEvaluationPort ai;
    private final ReportService reports;
    private final TransactionTemplate transaction;

    public EvaluationService(SubmissionRepository submissions, AssignmentRepository assignments,
                             OrganizationRepository organizations, SandboxExecutor sandbox, AiEvaluationPort ai,
                             ReportService reports, TransactionTemplate transaction) {
        this.submissions = submissions;
        this.assignments = assignments;
        this.organizations = organizations;
        this.sandbox = sandbox;
        this.ai = ai;
        this.reports = reports;
        this.transaction = transaction;
    }

    // Not @Transactional: every status change is committed on its own, so RUNNING is visible while the
    // sandbox works. Changes are conditional updates, so a slow or redelivered run never overwrites a
    // submission that another worker already finished. Any failure marks RETRYING and is rethrown.
    public void evaluate(UUID submissionId) {
        Submission submission = submissions.findById(submissionId).orElse(null);
        if (submission == null) {
            log.warn("Evaluation skipped: submission {} not found", submissionId);
            return;
        }
        if (organizations.existsByIdAndActiveFalse(submission.getOrganizationId())) {
            log.warn("Submission {} failed: its organization is suspended", submissionId);
            move(submissionId, SubmissionStatus.FAILED);
            return;
        }
        if (move(submissionId, SubmissionStatus.RUNNING) == 0) {
            log.info("Evaluation skipped: submission {} is already finished", submissionId);
            return;
        }
        Assignment assignment = assignments.findById(submission.getAssignmentId()).orElse(null);
        if (assignment == null || !assignment.isReady()) {
            log.warn("Submission {} failed: its assignment is missing or no longer has test cases and rubric",
                    submissionId);
            move(submissionId, SubmissionStatus.FAILED);
            return;
        }
        try {
            // Visible cases first: /tmp outlives a case, and the student sees the output of visible ones, so a
            // hidden stdin must never be read before them.
            List<TestCase> cases = assignment.getTestCases().stream()
                    .sorted(java.util.Comparator.comparing(TestCase::hidden)).toList();
            List<SandboxResult> results = sandbox.run(submission.getFiles(), cases.stream().map(TestCase::stdin).toList());
            List<TestResult> tests = TestComparator.compare(cases, results);
            String statement = assignment.getTitle() + "\n\n" + assignment.getDescription();
            AiReview review = ai.review(statement, submission.getFiles(), assignment.getRubric(), tests);
            Report report = Grader.grade(assignment.getTestsWeight(), tests, review);
            transaction.executeWithoutResult(status -> {
                if (move(submissionId, SubmissionStatus.GRADED) == 0) {
                    log.info("Report of submission {} dropped: another worker finished it first", submissionId);
                    return;
                }
                reports.save(submissionId, submission.getOrganizationId(), report);
            });
        } catch (RuntimeException e) {
            log.error("Evaluation of submission {} failed: {}", submissionId, e.toString());
            try {
                move(submissionId, SubmissionStatus.RETRYING);
            } catch (RuntimeException marking) {
                e.addSuppressed(marking);
            }
            throw e;
        }
    }

    /** Final state after the retries are exhausted; a finished submission is left untouched. */
    public void markFailed(UUID submissionId) {
        move(submissionId, SubmissionStatus.FAILED);
    }

    private int move(UUID submissionId, SubmissionStatus status) {
        return submissions.transition(submissionId, status, Instant.now());
    }
}
