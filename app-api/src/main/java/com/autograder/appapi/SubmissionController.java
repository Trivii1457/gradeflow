package com.autograder.appapi;

import com.autograder.grading.ReportService;
import com.autograder.shared.Queues;
import com.autograder.shared.contracts.Report;
import com.fasterxml.jackson.annotation.JsonInclude;
import java.math.BigDecimal;
import com.autograder.submissions.Submission;
import com.autograder.submissions.SubmissionService;
import com.autograder.submissions.SubmissionStatus;
import com.autograder.submissions.SubmissionSummary;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import com.autograder.shared.CurrentUserProvider;
import com.autograder.identity.User;
import com.autograder.identity.UserRepository;
import com.autograder.shared.AuthenticatedUser;
import com.autograder.shared.BusinessException;
import com.autograder.shared.UserRole;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.amqp.AmqpException;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1")
public class SubmissionController {

    private static final Logger log = LoggerFactory.getLogger(SubmissionController.class);

    private final SubmissionService submissions;
    private final RabbitTemplate rabbit;
    private final CurrentUserProvider currentUser;
    private final UserRepository users;
    private final ReportService reports;

    public SubmissionController(SubmissionService submissions, RabbitTemplate rabbit,
                                CurrentUserProvider currentUser, UserRepository users, ReportService reports) {
        this.reports = reports;
        this.users = users;
        this.submissions = submissions;
        this.rabbit = rabbit;
        this.currentUser = currentUser;
    }

    public record FileItem(String path, String content) {
    }

    public record SubmissionRequest(List<FileItem> files) {
    }

    public record SubmissionAccepted(UUID submissionId, String status) {
    }

    public record SubmissionView(UUID submissionId, String status, Map<String, String> files,
                                 Instant createdAt, Instant updatedAt) {
    }

    /** studentName is only filled for teachers and admins; finalScore is null until the submission is graded. */
    public record SubmissionItem(UUID submissionId, UUID studentId, String studentName, String status,
                                 BigDecimal finalScore, Instant createdAt, Instant updatedAt) {
    }

    public record SubmissionPage(List<SubmissionItem> items, int page, int size, long total) {
    }

    @PostMapping("/assignments/{assignmentId}/submissions")
    public ResponseEntity<SubmissionAccepted> register(@PathVariable UUID assignmentId,
                                                       @RequestBody SubmissionRequest request) {
        Submission submission = submissions.register(assignmentId, toMap(request.files()), currentUser.requireUser());
        return publish(submission);
    }

    @PostMapping("/submissions/{submissionId}/retry")
    public ResponseEntity<SubmissionAccepted> retry(@PathVariable UUID submissionId) {
        return publish(submissions.requeue(submissionId, currentUser.requireUser()));
    }

    // The row is already committed as QUEUED; if the broker is down it must not stay in progress.
    private ResponseEntity<SubmissionAccepted> publish(Submission submission) {
        try {
            rabbit.convertAndSend(Queues.SUBMISSIONS, submission.getId().toString());
        } catch (AmqpException e) {
            log.error("Could not publish submission {}: {}", submission.getId(), e.toString());
            try {
                submissions.markFailed(submission.getId());
            } catch (RuntimeException marking) {
                log.error("Could not mark submission {} as FAILED: {}", submission.getId(), marking.toString());
            }
            throw new BusinessException(503, "The evaluation queue is unavailable; please try again in a moment");
        }
        return ResponseEntity.accepted().body(new SubmissionAccepted(submission.getId(), SubmissionStatus.QUEUED.name()));
    }

    // Duplicates must be caught here: a map would silently keep only one of them.
    private static Map<String, String> toMap(List<FileItem> items) {
        if (items == null) {
            throw new BusinessException(400, "files is required");
        }
        Map<String, String> files = new HashMap<>();
        for (FileItem item : items) {
            if (item == null || item.path() == null || item.content() == null) {
                throw new BusinessException(400, "Every file needs a path and a content");
            }
            if (files.put(item.path(), item.content()) != null) {
                throw new BusinessException(400, "Duplicate file path: " + item.path());
            }
        }
        return files;
    }

    @GetMapping("/assignments/{assignmentId}/submissions")
    public SubmissionPage list(@PathVariable UUID assignmentId, @RequestParam(defaultValue = "0") int page,
                               @RequestParam(defaultValue = "20") int size) {
        if (page < 0 || size < 1 || size > 100) {
            throw new BusinessException(400, "page must be >= 0 and size between 1 and 100");
        }
        AuthenticatedUser user = currentUser.requireUser();
        Page<SubmissionSummary> found = submissions.list(assignmentId, user, PageRequest.of(page, size,
                Sort.by(Sort.Order.desc("createdAt"), Sort.Order.asc("id"))));
        Map<UUID, String> names = user.role() == UserRole.STUDENT ? Map.of()
                : users.findAllById(found.map(SubmissionSummary::getStudentId).filter(Objects::nonNull).toSet()).stream()
                        .filter(u -> user.organizationId().equals(u.getOrganizationId()))
                        .collect(Collectors.toMap(User::getId, User::getFullName));
        Map<UUID, BigDecimal> scores = reports.scores(found.map(SubmissionSummary::getId).getContent());
        return new SubmissionPage(found.map(s -> new SubmissionItem(s.getId(), s.getStudentId(),
                names.get(s.getStudentId()), s.getStatus().name(), scores.get(s.getId()), s.getCreatedAt(),
                s.getUpdatedAt())).getContent(), page, size, found.getTotalElements());
    }

    @GetMapping("/submissions/{submissionId}")
    public SubmissionView get(@PathVariable UUID submissionId) {
        Submission submission = submissions.get(submissionId, currentUser.requireUser());
        return new SubmissionView(submission.getId(), submission.getStatus().name(), submission.getFiles(),
                submission.getCreatedAt(), submission.getUpdatedAt());
    }

    /** Fields a student must not see are null and therefore absent from the JSON. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record CaseView(String name, boolean hidden, boolean passed, Boolean timedOut, Integer exitCode,
                           String stdin, String expectedOutput, String stdout, String stderr, Long durationMs) {
    }

    public record TestsView(int passed, int total, List<CaseView> cases) {
    }

    public record ReportView(UUID submissionId, String status, BigDecimal finalScore, TestsView tests,
                             List<com.autograder.shared.contracts.RubricScore> rubric,
                             List<com.autograder.shared.contracts.Annotation> annotations, String model) {
    }

    @GetMapping("/submissions/{submissionId}/report")
    public ReportView report(@PathVariable UUID submissionId) {
        AuthenticatedUser user = currentUser.requireUser();
        Submission submission = submissions.get(submissionId, user); // permission first, before the cache
        if (submission.getStatus() != SubmissionStatus.GRADED) {
            throw new BusinessException(409, submission.getStatus() == SubmissionStatus.FAILED
                    ? "Evaluation of this submission failed, so there is no report"
                    : "Submission is not graded yet");
        }
        Report report = reports.find(submissionId);
        if (report == null) {
            throw new BusinessException(404, "Report not found");
        }
        boolean redact = user.role() == UserRole.STUDENT;
        List<CaseView> cases = report.tests().stream().map(t -> t.hidden() && redact
                ? new CaseView(t.name(), true, t.passed(), null, null, null, null, null, null, null)
                : new CaseView(t.name(), t.hidden(), t.passed(), t.timedOut(), t.exitCode(), t.stdin(),
                        t.expectedOutput(), t.stdout(), t.stderr(), t.durationMs())).toList();
        return new ReportView(submissionId, submission.getStatus().name(), report.finalScore(),
                new TestsView(report.testsPassed(), report.testsTotal(), cases), report.rubric(),
                report.annotations(), report.model());
    }
}
