package com.autograder.assignments;

import com.autograder.identity.Organization;
import com.autograder.identity.OrganizationRepository;
import com.autograder.identity.Plan;
import com.autograder.shared.AuthenticatedUser;
import com.autograder.shared.BusinessException;
import com.autograder.shared.StoredText;
import com.autograder.shared.UserRole;
import com.autograder.shared.contracts.Criterion;
import com.autograder.shared.contracts.TestCase;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class CourseService {

    private static final char[] CODE_CHARS = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789".toCharArray();
    private static final int MAX_TEST_CASES = 20;
    private static final int MAX_CRITERIA = 10;
    private static final int MAX_TEXT_BYTES = 16 * 1024;
    private final SecureRandom random = new SecureRandom();
    private final CourseRepository courses;
    private final CourseEnrollmentRepository enrollments;
    private final AssignmentRepository assignments;
    private final OrganizationRepository organizations;

    public CourseService(CourseRepository courses, CourseEnrollmentRepository enrollments,
                         AssignmentRepository assignments, OrganizationRepository organizations) {
        this.courses = courses;
        this.enrollments = enrollments;
        this.assignments = assignments;
        this.organizations = organizations;
    }

    @Transactional
    public Course createCourse(AuthenticatedUser user, String name, String description) {
        requireRole(user, UserRole.TEACHER, UserRole.ADMIN);
        if (name == null || name.isBlank()) {
            throw new BusinessException(400, "Course name must not be empty");
        }
        // The row lock makes concurrent creations in one organization count one after another.
        Organization organization = organizations.findForUpdateById(user.organizationId()).orElseThrow();
        Plan plan = organization.getPlan();
        if (courses.countByOrganizationId(organization.getId()) >= plan.maxCourses()) {
            throw new BusinessException(402, "Plan " + plan + " allows at most " + plan.maxCourses() + " courses");
        }
        String code;
        do {
            code = inviteCode();
        } while (courses.existsByInviteCode(code));
        return courses.save(new Course(UUID.randomUUID(), user.organizationId(), name.trim(),
                description == null ? "" : description, code, user.userId(), Instant.now()));
    }

    @Transactional(readOnly = true)
    public List<Course> listCourses(AuthenticatedUser user) {
        requireOrganization(user);
        if (user.role() == UserRole.ADMIN) {
            return courses.findByOrganizationId(user.organizationId());
        }
        if (user.role() == UserRole.TEACHER) {
            return courses.findByTeacherId(user.userId());
        }
        List<Course> result = new ArrayList<>();
        for (CourseEnrollment enrollment : enrollments.findByStudentId(user.userId())) {
            courses.findById(enrollment.getCourseId()).ifPresent(result::add);
        }
        return result;
    }

    @Transactional
    public CourseEnrollment join(AuthenticatedUser user, String inviteCode) {
        requireRole(user, UserRole.STUDENT);
        Course course = courses.findByInviteCodeAndOrganizationId(
                        inviteCode == null ? "" : inviteCode.trim().toUpperCase(), user.organizationId())
                .orElseThrow(() -> new BusinessException(404, "Course not found"));
        if (enrollments.existsByCourseIdAndStudentId(course.getId(), user.userId())) {
            throw new BusinessException(409, "Student is already enrolled");
        }
        return enrollments.save(new CourseEnrollment(UUID.randomUUID(), course.getOrganizationId(), course.getId(),
                user.userId(), Instant.now()));
    }

    @Transactional
    public Assignment createAssignment(AuthenticatedUser user, UUID courseId, String title,
                                       String description, String language, java.time.Instant dueDate,
                                       Integer testsWeight) {
        requireCourseTeacher(user, courseId);
        if (testsWeight != null && (testsWeight < 0 || testsWeight > 100)) {
            throw new BusinessException(400, "testsWeight must be between 0 and 100");
        }
        if (title == null || title.isBlank()) {
            throw new BusinessException(400, "Assignment title must not be empty");
        }
        String selectedLanguage = language == null || language.isBlank() ? "PYTHON" : language.toUpperCase();
        if (!"PYTHON".equals(selectedLanguage)) {
            throw new BusinessException(400, "Unsupported language: " + selectedLanguage);
        }
        Assignment assignment = new Assignment(UUID.randomUUID(), user.organizationId(), courseId, title.trim(),
                description == null ? "" : description, selectedLanguage, dueDate, Instant.now());
        if (testsWeight != null) {
            assignment.setTestsWeight(testsWeight);
        }
        return assignments.save(assignment);
    }

    @Transactional(readOnly = true)
    public Assignment assignment(AuthenticatedUser user, UUID assignmentId) {
        Assignment assignment = findAssignment(user, assignmentId);
        // Historical assignments without a course are visible to admins only.
        boolean allowed = assignment.getCourseId() == null
                ? user.role() == UserRole.ADMIN
                : canAccessCourse(user, course(user, assignment.getCourseId()));
        if (!allowed) {
            throw new BusinessException(403, "You do not have access to this assignment");
        }
        return assignment;
    }

    @Transactional
    public Assignment setTestCases(AuthenticatedUser user, UUID assignmentId, List<TestCase> items) {
        Assignment assignment = editableAssignment(user, assignmentId);
        requireItems(items, MAX_TEST_CASES, "test cases");
        List<TestCase> clean = new ArrayList<>();
        Set<String> names = new HashSet<>();
        for (TestCase item : items) {
            String name = item.name() == null ? "" : item.name().trim();
            if (name.isEmpty() || !names.add(name)) {
                throw new BusinessException(400, "Test case names must be non-blank and unique");
            }
            String stdin = item.stdin() == null ? "" : item.stdin();
            String expected = item.expectedOutput() == null ? "" : item.expectedOutput();
            requireText(name, 255, "Test case name");
            requireText(stdin, MAX_TEXT_BYTES, "stdin");
            requireText(expected, MAX_TEXT_BYTES, "expectedOutput");
            clean.add(new TestCase(name, stdin, expected, item.hidden()));
        }
        assignment.setTestCases(clean);
        return assignment;
    }

    @Transactional
    public Assignment setRubric(AuthenticatedUser user, UUID assignmentId, List<Criterion> items) {
        Assignment assignment = editableAssignment(user, assignmentId);
        requireItems(items, MAX_CRITERIA, "criteria");
        List<Criterion> clean = new ArrayList<>();
        Set<String> names = new HashSet<>();
        for (Criterion item : items) {
            String name = item.name() == null ? "" : item.name().trim();
            if (name.isEmpty() || !names.add(name.toLowerCase())) {
                throw new BusinessException(400, "Criterion names must be non-blank and unique");
            }
            if (item.maxScore() <= 0) {
                throw new BusinessException(400, "Criterion maxScore must be positive");
            }
            String description = item.description() == null ? "" : item.description();
            requireText(name, 255, "Criterion name");
            requireText(description, MAX_TEXT_BYTES, "Criterion description");
            clean.add(new Criterion(name, description, item.maxScore()));
        }
        assignment.setRubric(clean);
        return assignment;
    }

    private Assignment editableAssignment(AuthenticatedUser user, UUID assignmentId) {
        Assignment assignment = findAssignment(user, assignmentId);
        if (assignment.getCourseId() == null) {
            requireRole(user, UserRole.ADMIN);
        } else {
            requireCourseTeacher(user, assignment.getCourseId());
        }
        return assignment;
    }

    /** Another organization's assignment is answered as missing, so its existence does not leak. */
    private Assignment findAssignment(AuthenticatedUser user, UUID assignmentId) {
        requireOrganization(user);
        return assignments.findById(assignmentId)
                .filter(assignment -> assignment.getOrganizationId().equals(user.organizationId()))
                .orElseThrow(() -> new BusinessException(404, "Assignment not found"));
    }

    private void requireCourseTeacher(AuthenticatedUser user, UUID courseId) {
        Course course = course(user, courseId);
        if (user.role() != UserRole.ADMIN &&
                (user.role() != UserRole.TEACHER || !course.getTeacherId().equals(user.userId()))) {
            throw new BusinessException(403, "Only the course teacher or an admin may manage assignments");
        }
    }

    private static void requireItems(List<?> items, int max, String what) {
        if (items == null || items.stream().anyMatch(java.util.Objects::isNull)) {
            throw new BusinessException(400, "Invalid " + what + " list");
        }
        if (items.size() > max) {
            throw new BusinessException(400, "At most " + max + " " + what + " are allowed");
        }
    }

    private static void requireText(String text, int maxBytes, String field) {
        if (!StoredText.isStorable(text)) {
            throw new BusinessException(400, field + " must not contain NUL or unpaired surrogate characters");
        }
        if (text.getBytes(StandardCharsets.UTF_8).length > maxBytes) {
            throw new BusinessException(400, field + " exceeds " + maxBytes + " bytes");
        }
    }

    @Transactional(readOnly = true)
    public List<Assignment> listAssignments(AuthenticatedUser user, UUID courseId) {
        Course course = course(user, courseId);
        if (!canAccessCourse(user, course)) {
            throw new BusinessException(403, "You do not have access to this course");
        }
        return assignments.findByCourseId(courseId);
    }

    @Transactional(readOnly = true)
    public Course course(AuthenticatedUser user, UUID courseId) {
        requireOrganization(user);
        return courses.findById(courseId)
                .filter(course -> course.getOrganizationId().equals(user.organizationId()))
                .orElseThrow(() -> new BusinessException(404, "Course not found"));
    }

    /** Tenant data needs an organization; the platform owner has none. */
    public static void requireOrganization(AuthenticatedUser user) {
        if (user.organizationId() == null) {
            throw new BusinessException(403, "Insufficient permissions");
        }
    }

    @Transactional(readOnly = true)
    public boolean enrolled(UUID courseId, UUID studentId) {
        return enrollments.existsByCourseIdAndStudentId(courseId, studentId);
    }

    private boolean canAccessCourse(AuthenticatedUser user, Course course) {
        return user.role() == UserRole.ADMIN
                || (user.role() == UserRole.TEACHER && course.getTeacherId().equals(user.userId()))
                || (user.role() == UserRole.STUDENT && enrolled(course.getId(), user.userId()));
    }

    private String inviteCode() {
        StringBuilder code = new StringBuilder(8);
        for (int i = 0; i < 8; i++) {
            code.append(CODE_CHARS[random.nextInt(CODE_CHARS.length)]);
        }
        return code.toString();
    }

    private static void requireRole(AuthenticatedUser user, UserRole... roles) {
        for (UserRole role : roles) {
            if (user.role() == role) return;
        }
        throw new BusinessException(403, "Insufficient permissions");
    }
}
