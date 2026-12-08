package com.autograder.appapi;

import com.autograder.assignments.Assignment;
import com.autograder.assignments.Course;
import com.autograder.assignments.CourseEnrollment;
import com.autograder.assignments.CourseService;
import com.autograder.shared.AuthenticatedUser;
import com.autograder.shared.CurrentUserProvider;
import com.autograder.shared.UserRole;
import com.autograder.shared.contracts.Criterion;
import com.autograder.shared.contracts.TestCase;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1")
public class CourseController {

    private final CourseService courses;
    private final CurrentUserProvider currentUser;

    public CourseController(CourseService courses, CurrentUserProvider currentUser) {
        this.courses = courses;
        this.currentUser = currentUser;
    }

    public record CourseRequest(@NotBlank @Size(max = 255) String name, String description) { }
    public record JoinRequest(@NotBlank String inviteCode) { }
    public record AssignmentRequest(@NotBlank @Size(max = 255) String title, String description, String language, Instant dueDate,
                                    Integer testsWeight) { }
    public record CourseView(UUID id, String name, String description, String inviteCode, UUID teacherId, Instant createdAt) {
        static CourseView from(Course course) {
            return new CourseView(course.getId(), course.getName(), course.getDescription(),
                    course.getInviteCode(), course.getTeacherId(), course.getCreatedAt());
        }
    }
    public record AssignmentView(UUID id, UUID courseId, String title, String description, String language,
                                 Instant dueDate, Instant createdAt, int testsWeight, boolean ready) {
        static AssignmentView from(Assignment assignment) {
            return new AssignmentView(assignment.getId(), assignment.getCourseId(), assignment.getTitle(),
                    assignment.getDescription(), assignment.getLanguage(), assignment.getDueDate(),
                    assignment.getCreatedAt(), assignment.getTestsWeight(), assignment.isReady());
        }
    }
    public record AssignmentDetailView(UUID id, UUID courseId, String title, String description, String language,
                                       Instant dueDate, Instant createdAt, int testsWeight, boolean ready,
                                       List<TestCase> testCases, List<Criterion> rubric) {
        static AssignmentDetailView from(Assignment a, AuthenticatedUser user) {
            // Students never see hidden cases.
            List<TestCase> cases = user.role() == UserRole.STUDENT
                    ? a.getTestCases().stream().filter(c -> !c.hidden()).toList() : a.getTestCases();
            return new AssignmentDetailView(a.getId(), a.getCourseId(), a.getTitle(), a.getDescription(),
                    a.getLanguage(), a.getDueDate(), a.getCreatedAt(), a.getTestsWeight(), a.isReady(),
                    cases, a.getRubric());
        }
    }
    public record EnrollmentView(UUID id, UUID courseId, UUID studentId, Instant enrolledAt) {
        static EnrollmentView from(CourseEnrollment enrollment) {
            return new EnrollmentView(enrollment.getId(), enrollment.getCourseId(), enrollment.getStudentId(), enrollment.getEnrolledAt());
        }
    }

    @PostMapping("/courses")
    public CourseView createCourse(@Valid @RequestBody CourseRequest request) {
        return CourseView.from(courses.createCourse(currentUser.requireUser(), request.name(), request.description()));
    }

    @GetMapping("/courses")
    public List<CourseView> listCourses() {
        return courses.listCourses(currentUser.requireUser()).stream().map(CourseView::from).toList();
    }

    @PostMapping("/courses/join")
    public EnrollmentView join(@Valid @RequestBody JoinRequest request) {
        return EnrollmentView.from(courses.join(currentUser.requireUser(), request.inviteCode()));
    }

    @PostMapping("/courses/{courseId}/assignments")
    public AssignmentView createAssignment(@PathVariable UUID courseId,
                                            @Valid @RequestBody AssignmentRequest request) {
        return AssignmentView.from(courses.createAssignment(currentUser.requireUser(), courseId,
                request.title(), request.description(), request.language(), request.dueDate(), request.testsWeight()));
    }

    @GetMapping("/courses/{courseId}/assignments")
    public List<AssignmentView> listAssignments(@PathVariable UUID courseId) {
        return courses.listAssignments(currentUser.requireUser(), courseId).stream().map(AssignmentView::from).toList();
    }

    @GetMapping("/assignments/{assignmentId}")
    public AssignmentDetailView assignment(@PathVariable UUID assignmentId) {
        AuthenticatedUser user = currentUser.requireUser();
        return AssignmentDetailView.from(courses.assignment(user, assignmentId), user);
    }

    @PutMapping("/assignments/{assignmentId}/test-cases")
    public AssignmentDetailView setTestCases(@PathVariable UUID assignmentId, @RequestBody List<TestCase> items) {
        AuthenticatedUser user = currentUser.requireUser();
        return AssignmentDetailView.from(courses.setTestCases(user, assignmentId, items), user);
    }

    @PutMapping("/assignments/{assignmentId}/rubric")
    public AssignmentDetailView setRubric(@PathVariable UUID assignmentId, @RequestBody List<Criterion> items) {
        AuthenticatedUser user = currentUser.requireUser();
        return AssignmentDetailView.from(courses.setRubric(user, assignmentId, items), user);
    }
}
