package com.autograder.submissions;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.autograder.assignments.Assignment;
import com.autograder.assignments.AssignmentRepository;
import com.autograder.assignments.CourseService;
import com.autograder.shared.AuthenticatedUser;
import com.autograder.shared.BusinessException;
import com.autograder.shared.UserRole;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.dao.DataIntegrityViolationException;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class SubmissionServiceTest {

    static final UUID ORG = UUID.randomUUID();

    @Mock SubmissionRepository submissions;
    @Mock AssignmentRepository assignments;
    @Mock CourseService courses;

    SubmissionService service;
    Assignment assignment;
    final UUID assignmentId = UUID.randomUUID();
    final AuthenticatedUser student = new AuthenticatedUser(UUID.randomUUID(), "s@example.com", UserRole.STUDENT, ORG, "org");
    final Map<String, String> main = Map.of("main.py", "print('hi')");

    @BeforeEach
    void setUp() {
        service = new SubmissionService(submissions, assignments, courses, 2);
        assignment = mock(Assignment.class);
        when(assignment.isReady()).thenReturn(true);
        when(assignment.getLanguage()).thenReturn("PYTHON");
        when(courses.assignment(student, assignmentId)).thenReturn(assignment);
        when(submissions.saveAndFlush(any())).thenAnswer(i -> i.getArgument(0));
    }

    private void assertStatus(Map<String, String> files, int status) {
        assertThatThrownBy(() -> service.register(assignmentId, files, student)).satisfies(e -> {
            int actual = e instanceof BusinessException b ? b.getStatus()
                    : ((SubmissionException) e).isNotFound() ? 404 : 400;
            assertThat(actual).isEqualTo(status);
        });
    }

    @Test
    void registersValidSubmissionAsQueued() {
        UUID assignmentOrganization = UUID.randomUUID();
        when(assignment.getOrganizationId()).thenReturn(assignmentOrganization);
        Submission result = service.register(assignmentId, main, student);

        assertThat(result.getStatus()).isEqualTo(SubmissionStatus.QUEUED);
        assertThat(result.getFiles()).isEqualTo(main);
        assertThat(result.getStudentId()).isEqualTo(student.userId());
        assertThat(result.getOrganizationId()).isEqualTo(assignmentOrganization); // owned like its assignment
    }

    @Test
    void requiresMainPy() {
        assertStatus(Map.of("other.py", "x"), 400);
        assertStatus(Map.of("main.py", "  "), 400);
        assertStatus(Map.of(), 400);
        assertStatus(null, 400);
    }

    @ParameterizedTest
    @ValueSource(strings = {"../x.py", "/etc/x.py", "a\\b.py", "x.txt", "", "a/../x.py", "x.py\n", "a//b.py"})
    void rejectsUnsafePaths(String path) {
        assertStatus(Map.of("main.py", "x", path, "x"), 400);
    }

    @Test
    void rejectsLongPath() {
        assertStatus(Map.of("main.py", "x", "a".repeat(200) + ".py", "x"), 400);
    }

    @Test
    void acceptsPackagePaths() {
        Map<String, String> files = Map.of("main.py", "x", "modelos/cuenta.py", "x", "modelos/__init__.py", "");
        assertThat(service.register(assignmentId, files, student).getFiles()).isEqualTo(files);
    }

    @Test
    void rejectsMoreThan20FilesOr256Kb() {
        Map<String, String> many = new HashMap<>(main);
        for (int i = 0; i < 20; i++) {
            many.put("f" + i + ".py", "x");
        }
        assertStatus(many, 400);
        assertStatus(Map.of("main.py", "x".repeat(256 * 1024), "b.py", "x"), 400);
        service.register(assignmentId, Map.of("main.py", "x".repeat(256 * 1024)), student);
    }

    @Test
    void rejectsNulCharacterAndUnpairedSurrogate() {
        assertStatus(Map.of("main.py", "a\u0000b"), 400);
        assertStatus(Map.of("main.py", "a\ud800b"), 400);
        service.register(assignmentId, Map.of("main.py", "ok 😀"), student);
    }

    @Test
    void rejectsNullContent() {
        Map<String, String> files = new HashMap<>(main);
        files.put("a.py", null);
        assertStatus(files, 400);
    }

    @Test
    void rejectsUnsupportedLanguage() {
        when(assignment.getLanguage()).thenReturn("JAVA");
        assertStatus(main, 400);
    }

    @Test
    void rejectsAssignmentThatIsNotReady() {
        when(assignment.isReady()).thenReturn(false);
        assertStatus(main, 409);
    }

    @Test
    void rejectsSecondSubmissionInProgress() {
        when(submissions.existsByAssignmentIdAndStudentIdAndStatusIn(assignmentId, student.userId(),
                List.of(SubmissionStatus.QUEUED, SubmissionStatus.RUNNING, SubmissionStatus.RETRYING))).thenReturn(true);
        assertStatus(main, 409);
    }

    @Test
    void retryingCountsAsInProgress() {
        when(submissions.existsByAssignmentIdAndStudentIdAndStatusIn(any(), any(), any())).thenReturn(false);
        when(submissions.existsByAssignmentIdAndStudentIdAndStatusIn(eq(assignmentId), eq(student.userId()),
                argThat(statuses -> statuses.contains(SubmissionStatus.RETRYING)))).thenReturn(true);
        assertStatus(main, 409);
    }

    @Test
    void requeueIsForTheCourseTeacherOrAdminOnly() {
        UUID id = UUID.randomUUID();
        Submission own = new Submission(ORG, assignmentId, student.userId(), main, true);
        when(submissions.findById(id)).thenReturn(java.util.Optional.of(own));
        assertThatThrownBy(() -> service.requeue(id, student))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getStatus()).isEqualTo(403));

        AuthenticatedUser admin = new AuthenticatedUser(UUID.randomUUID(), "a@example.com", UserRole.ADMIN, ORG, "org");
        when(submissions.requeue(eq(id), any(), any())).thenReturn(0);
        assertThatThrownBy(() -> service.requeue(id, admin))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getStatus()).isEqualTo(409));
        when(submissions.requeue(eq(id), any(), any())).thenReturn(1);
        assertThat(service.requeue(id, admin)).isSameAs(own);
    }

    @Test
    void translatesInProgressIndexViolationToConflict() {
        when(submissions.saveAndFlush(any())).thenThrow(new DataIntegrityViolationException("x",
                new org.hibernate.exception.ConstraintViolationException("x", new java.sql.SQLException(),
                        "uq_submissions_in_progress")));
        assertStatus(main, 409);
    }

    @Test
    void rethrowsOtherIntegrityViolations() {
        DataIntegrityViolationException fk = new DataIntegrityViolationException("x",
                new org.hibernate.exception.ConstraintViolationException("x", new java.sql.SQLException(), "fk_other"));
        when(submissions.saveAndFlush(any())).thenThrow(fk);
        assertThatThrownBy(() -> service.register(assignmentId, main, student)).isSameAs(fk);
    }

    @Test
    void studentPastDueDateGets422ButAdminIsAccepted() {
        when(assignment.getDueDate()).thenReturn(java.time.Instant.now().minusSeconds(60));
        assertStatus(main, 422);
        AuthenticatedUser admin = new AuthenticatedUser(UUID.randomUUID(), "a@example.com", UserRole.ADMIN, ORG, "org");
        when(courses.assignment(admin, assignmentId)).thenReturn(assignment);
        assertThat(service.register(assignmentId, main, admin).getStatus()).isEqualTo(SubmissionStatus.QUEUED);
    }

    @Test
    void ruleOrderReadyThenFilesThenInProgress() {
        when(assignment.isReady()).thenReturn(false);
        assertStatus(Map.of("other.py", "x"), 409);
        when(assignment.isReady()).thenReturn(true);
        when(submissions.existsByAssignmentIdAndStudentIdAndStatusIn(any(), any(), any())).thenReturn(true);
        assertStatus(Map.of("other.py", "x"), 400);
        when(assignment.getDueDate()).thenReturn(java.time.Instant.now().minusSeconds(60));
        assertStatus(Map.of("other.py", "x"), 422);
    }

    @Test
    void adminIsLimitedByInProgressRuleToo() {
        AuthenticatedUser admin = new AuthenticatedUser(UUID.randomUUID(), "a@example.com", UserRole.ADMIN, ORG, "org");
        when(courses.assignment(admin, assignmentId)).thenReturn(assignment);
        when(submissions.existsByAssignmentIdAndStudentIdAndStatusIn(assignmentId, admin.userId(),
                List.of(SubmissionStatus.QUEUED, SubmissionStatus.RUNNING, SubmissionStatus.RETRYING))).thenReturn(true);
        assertThatThrownBy(() -> service.register(assignmentId, main, admin))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getStatus()).isEqualTo(409));
    }

    @Test
    void organizationAtTheInProgressCapGets429() {
        when(assignment.getOrganizationId()).thenReturn(ORG);
        when(submissions.countByOrganizationIdAndStatusIn(ORG,
                List.of(SubmissionStatus.QUEUED, SubmissionStatus.RUNNING, SubmissionStatus.RETRYING))).thenReturn(2L);
        assertStatus(main, 429);
        when(submissions.countByOrganizationIdAndStatusIn(any(), any())).thenReturn(1L);
        assertThat(service.register(assignmentId, main, student).getStatus()).isEqualTo(SubmissionStatus.QUEUED);
    }

    @Test
    void rejectsTeacher() {
        AuthenticatedUser teacher = new AuthenticatedUser(UUID.randomUUID(), "t@example.com", UserRole.TEACHER, ORG, "org");
        assertThatThrownBy(() -> service.register(assignmentId, main, teacher))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getStatus()).isEqualTo(403));
    }
}
