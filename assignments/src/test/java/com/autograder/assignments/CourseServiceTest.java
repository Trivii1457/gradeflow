package com.autograder.assignments;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.when;

import com.autograder.identity.OrganizationRepository;
import com.autograder.shared.AuthenticatedUser;
import com.autograder.shared.BusinessException;
import com.autograder.shared.UserRole;
import java.time.Instant;
import com.autograder.shared.contracts.Criterion;
import com.autograder.shared.contracts.TestCase;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class CourseServiceTest {

    static final UUID ORG = UUID.randomUUID();

    @Mock CourseRepository courses;
    @Mock CourseEnrollmentRepository enrollments;
    @Mock AssignmentRepository assignments;
    @Mock OrganizationRepository organizations;

    CourseService service;
    UUID courseId;
    UUID teacherId;

    @BeforeEach
    void setUp() {
        service = new CourseService(courses, enrollments, assignments, organizations);
        courseId = UUID.randomUUID();
        teacherId = UUID.randomUUID();
    }

    @Test
    void rejectsTeacherCreatingAssignmentInAnotherTeachersCourse() {
        Course course = new Course(courseId, ORG, "Course", "", "ABCDEFGH", teacherId, Instant.now());
        when(courses.findById(courseId)).thenReturn(Optional.of(course));
        AuthenticatedUser otherTeacher = new AuthenticatedUser(UUID.randomUUID(), "other@example.com", UserRole.TEACHER, ORG, "org");

        assertThatThrownBy(() -> service.createAssignment(otherTeacher, courseId, "Task", "", "PYTHON", null, null))
                .isInstanceOf(BusinessException.class)
                .satisfies(error -> org.assertj.core.api.Assertions.assertThat(((BusinessException) error).getStatus()).isEqualTo(403));
    }

    @Test
    void rejectsStudentJoiningUnknownInviteCode() {
        when(courses.findByInviteCodeAndOrganizationId("UNKNOWN", ORG)).thenReturn(Optional.empty());
        AuthenticatedUser student = new AuthenticatedUser(UUID.randomUUID(), "student@example.com", UserRole.STUDENT, ORG, "org");

        assertThatThrownBy(() -> service.join(student, "unknown"))
                .isInstanceOf(BusinessException.class)
                .satisfies(error -> org.assertj.core.api.Assertions.assertThat(((BusinessException) error).getStatus()).isEqualTo(404));
    }

    private Assignment ownedAssignment() {
        Course course = new Course(courseId, ORG, "Course", "", "ABCDEFGH", teacherId, Instant.now());
        when(courses.findById(courseId)).thenReturn(Optional.of(course));
        Assignment assignment = new Assignment(UUID.randomUUID(), ORG, courseId, "Task", "", "PYTHON", null, Instant.now());
        when(assignments.findById(assignment.getId())).thenReturn(Optional.of(assignment));
        return assignment;
    }

    private AuthenticatedUser owner() {
        return new AuthenticatedUser(teacherId, "t@example.com", UserRole.TEACHER, ORG, "org");
    }

    private void assertStatus(Runnable call, int status) {
        assertThatThrownBy(call::run).isInstanceOf(BusinessException.class)
                .satisfies(e -> assertThat(((BusinessException) e).getStatus()).isEqualTo(status));
    }

    @Test
    void onlyCourseTeacherOrAdminSetsTestCases() {
        Assignment a = ownedAssignment();
        AuthenticatedUser other = new AuthenticatedUser(UUID.randomUUID(), "o@example.com", UserRole.TEACHER, ORG, "org");
        assertStatus(() -> service.setTestCases(other, a.getId(), List.of()), 403);
        service.setTestCases(owner(), a.getId(), List.of(new TestCase("t1", "1", "1", false)));
        assertThat(a.getTestCases()).hasSize(1);
    }

    @Test
    void rejectsMoreThan20TestCases() {
        Assignment a = ownedAssignment();
        List<TestCase> cases = java.util.stream.IntStream.range(0, 21)
                .mapToObj(i -> new TestCase("t" + i, "", "", false)).toList();
        assertStatus(() -> service.setTestCases(owner(), a.getId(), cases), 400);
    }

    @Test
    void rejectsDuplicateCriterionNames() {
        Assignment a = ownedAssignment();
        assertStatus(() -> service.setRubric(owner(), a.getId(),
                List.of(new Criterion("Style", "", 5), new Criterion(" style ", "", 5))), 400);
    }

    @Test
    void rejectsNonPositiveMaxScore() {
        Assignment a = ownedAssignment();
        assertStatus(() -> service.setRubric(owner(), a.getId(), List.of(new Criterion("Style", "", 0))), 400);
    }

    @Test
    void rejectsExpectedOutputOver16Kb() {
        Assignment a = ownedAssignment();
        assertStatus(() -> service.setTestCases(owner(), a.getId(),
                List.of(new TestCase("t", "", "x".repeat(16 * 1024 + 1), false))), 400);
        service.setTestCases(owner(), a.getId(), List.of(new TestCase("t", "", "x".repeat(16 * 1024), false)));
    }

    @Test
    void rejectsNullItemNullByteAndBadWeight() {
        Assignment a = ownedAssignment();
        assertStatus(() -> service.setTestCases(owner(), a.getId(), java.util.Collections.singletonList(null)), 400);
        assertStatus(() -> service.setTestCases(owner(), a.getId(),
                List.of(new TestCase("t", "a\u0000b", "", false))), 400);
        assertStatus(() -> service.setTestCases(owner(), a.getId(),
                List.of(new TestCase("t", "a\ud800b", "", false))), 400);
        assertStatus(() -> service.createAssignment(owner(), courseId, "T", "", "PYTHON", null, 101), 400);
    }

    @Test
    void assignmentIsReadyOnlyWithTestsAndRubric() {
        Assignment a = ownedAssignment();
        assertThat(a.isReady()).isFalse();
        service.setTestCases(owner(), a.getId(), List.of(new TestCase("t", null, null, true)));
        assertThat(a.isReady()).isFalse();
        assertThat(a.getTestCases().get(0).stdin()).isEmpty();
        service.setRubric(owner(), a.getId(), List.of(new Criterion("Style", null, 5)));
        assertThat(a.isReady()).isTrue();
        service.setTestCases(owner(), a.getId(), List.of());
        assertThat(a.isReady()).isFalse();
    }
}
