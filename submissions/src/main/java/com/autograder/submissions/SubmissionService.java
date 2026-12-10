package com.autograder.submissions;

import com.autograder.assignments.Assignment;
import com.autograder.assignments.AssignmentRepository;
import com.autograder.assignments.CourseService;
import com.autograder.assignments.Course;
import com.autograder.shared.AuthenticatedUser;
import com.autograder.shared.BusinessException;
import com.autograder.shared.StoredText;
import com.autograder.shared.UserRole;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;
import org.hibernate.exception.ConstraintViolationException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class SubmissionService {

    static final int MAX_FILES = 20;
    static final int MAX_TOTAL_BYTES = 256 * 1024;
    private static final String IN_PROGRESS_INDEX = "uq_submissions_in_progress";
    private static final int MAX_PATH_LENGTH = 200;
    private static final Pattern PATH = Pattern.compile("[A-Za-z_]\\w*(/[A-Za-z_]\\w*)*\\.py");
    private static final List<SubmissionStatus> IN_PROGRESS = List.of(SubmissionStatus.QUEUED, SubmissionStatus.RUNNING,
            SubmissionStatus.RETRYING);

    private final SubmissionRepository submissions;
    private final AssignmentRepository assignments;
    private final CourseService courses;
    private final int maxInProgressPerOrganization;

    public SubmissionService(SubmissionRepository submissions, AssignmentRepository assignments, CourseService courses,
                             @Value("${submissions.max-in-progress-per-organization:30}") int maxInProgressPerOrganization) {
        this.submissions = submissions;
        this.assignments = assignments;
        this.courses = courses;
        this.maxInProgressPerOrganization = maxInProgressPerOrganization;
    }

    @Transactional
    public Submission register(UUID assignmentId, Map<String, String> files, AuthenticatedUser user) {
        if (user == null || (user.role() != UserRole.STUDENT && user.role() != UserRole.ADMIN)) {
            throw new BusinessException(403, "Only students or admins may submit code");
        }
        Assignment assignment = courses.assignment(user, assignmentId);
        if (!assignment.isReady()) {
            throw new BusinessException(409, "Assignment has no test cases or rubric yet");
        }
        if (!"PYTHON".equals(assignment.getLanguage())) {
            throw SubmissionException.validation("Unsupported language: " + assignment.getLanguage());
        }
        boolean student = user.role() == UserRole.STUDENT;
        if (student && assignment.getDueDate() != null && Instant.now().isAfter(assignment.getDueDate())) {
            throw new BusinessException(422, "Assignment submission deadline has passed");
        }
        validate(files);
        if (submissions.existsByAssignmentIdAndStudentIdAndStatusIn(assignmentId, user.userId(), IN_PROGRESS)) {
            throw inProgress();
        }
        // ponytail: two simultaneous requests can both pass at cap - 1; add a lock if that overshoot ever matters.
        if (submissions.countByOrganizationIdAndStatusIn(assignment.getOrganizationId(), IN_PROGRESS)
                >= maxInProgressPerOrganization) {
            throw new BusinessException(429,
                    "Your organization has too many submissions being evaluated; try again in a few minutes");
        }
        try {
            // Flush now so the partial unique index catches two simultaneous requests.
            return submissions.saveAndFlush(new Submission(assignment.getOrganizationId(), assignmentId,
                    user.userId(), Map.copyOf(files), true));
        } catch (DataIntegrityViolationException e) {
            if (violates(e, IN_PROGRESS_INDEX)) {
                throw inProgress();
            }
            throw e;
        }
    }

    /** A live attempt updates its row at least every 4 minutes, so 15 without news means nobody is working on it. */
    private static final Duration STALE_AFTER = Duration.ofMinutes(15);

    // Not @Transactional: the index violation must not leave a rollback-only transaction behind.
    public Submission requeue(UUID submissionId, AuthenticatedUser user) {
        if (user.role() == UserRole.STUDENT) {
            throw new BusinessException(403, "Only the teacher of the course or an admin may requeue a submission");
        }
        Submission submission = get(submissionId, user); // 404, or 403 for another teacher
        Instant now = Instant.now();
        int updated;
        try {
            updated = submissions.requeue(submissionId, now, now.minus(STALE_AFTER));
        } catch (DataIntegrityViolationException e) {
            if (violates(e, IN_PROGRESS_INDEX)) {
                throw new BusinessException(409, "The student already has a newer submission in progress for this assignment");
            }
            throw e;
        }
        if (updated == 0) {
            throw new BusinessException(409, "Only failed, queued or stalled submissions can be requeued");
        }
        return submission;
    }

    /** Called when the message could not be published: otherwise the row would lock the student out. */
    public void markFailed(UUID submissionId) {
        submissions.transition(submissionId, SubmissionStatus.FAILED, Instant.now());
    }

    private static boolean violates(Throwable e, String constraint) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof ConstraintViolationException c && constraint.equalsIgnoreCase(c.getConstraintName())) {
                return true;
            }
        }
        return false;
    }

    private static BusinessException inProgress() {
        return new BusinessException(409, "You already have a submission in progress for this assignment");
    }

    private static void validate(Map<String, String> files) {
        if (files == null || files.size() > MAX_FILES) {
            throw SubmissionException.validation("A submission needs between 1 and " + MAX_FILES + " files");
        }
        long total = 0;
        for (Map.Entry<String, String> file : files.entrySet()) {
            String path = file.getKey();
            String content = file.getValue();
            if (path == null || content == null || path.length() > MAX_PATH_LENGTH
                    || !PATH.matcher(path).matches()) {
                throw SubmissionException.validation("Invalid file path: " + path);
            }
            if (!StoredText.isStorable(content)) {
                throw SubmissionException.validation(path + " must not contain NUL or unpaired surrogate characters");
            }
            total += content.getBytes(StandardCharsets.UTF_8).length;
        }
        if (total > MAX_TOTAL_BYTES) {
            throw SubmissionException.validation("Files exceed " + MAX_TOTAL_BYTES + " bytes in total");
        }
        String main = files.get("main.py");
        if (main == null || main.isBlank()) {
            throw SubmissionException.validation("main.py is required and must not be blank");
        }
    }

    @Transactional(readOnly = true)
    public Page<SubmissionSummary> list(UUID assignmentId, AuthenticatedUser user, Pageable page) {
        courses.assignment(user, assignmentId);
        return user.role() == UserRole.STUDENT
                ? submissions.findSummariesByAssignmentIdAndStudentId(assignmentId, user.userId(), page)
                : submissions.findSummariesByAssignmentId(assignmentId, page);
    }

    private Submission get(UUID submissionId) {
        return submissions.findById(submissionId)
                .orElseThrow(() -> SubmissionException.notFound("Submission not found"));
    }

    @Transactional(readOnly = true)
    public Submission get(UUID submissionId, AuthenticatedUser user) {
        CourseService.requireOrganization(user);
        Submission submission = get(submissionId);
        if (!submission.getOrganizationId().equals(user.organizationId())) {
            throw SubmissionException.notFound("Submission not found");
        }
        if (user.role() == UserRole.ADMIN) {
            return submission;
        }
        Assignment assignment = assignments.findById(submission.getAssignmentId())
                .orElseThrow(() -> SubmissionException.notFound("Assignment not found"));
        Course course = assignment.getCourseId() == null ? null : courses.course(user, assignment.getCourseId());
        boolean allowed = user.role() == UserRole.STUDENT && user.userId().equals(submission.getStudentId())
                || user.role() == UserRole.TEACHER && course != null && user.userId().equals(course.getTeacherId());
        if (!allowed) {
            throw new BusinessException(403, "You do not have access to this submission");
        }
        return submission;
    }
}
