package com.autograder.identity;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.autograder.shared.BusinessException;
import com.autograder.shared.UserRole;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.security.crypto.password.PasswordEncoder;

@ExtendWith(MockitoExtension.class)
class AuthServiceTest {

    @Mock UserRepository users;
    @Mock OrganizationRepository organizations;
    @Mock PasswordEncoder encoder;
    @Mock JwtTokenService tokens;

    AuthService service;
    Organization organization;

    @BeforeEach
    void setUp() {
        service = new AuthService(users, organizations, encoder, tokens);
        organization = organization("code");
    }

    private Organization organization(String teacherCode) {
        Organization org = new Organization(UUID.randomUUID(), "Org", "org", Plan.BASIC, null, teacherCode, Instant.now());
        lenient().when(organizations.findBySlug("org")).thenReturn(Optional.of(org));
        return org;
    }

    @Test
    void rejectsAdminSelfRegistration() {
        assertThatThrownBy(() -> service.register("org", "admin@example.com", "secret", "Admin", UserRole.ADMIN, null))
                .isInstanceOf(BusinessException.class)
                .satisfies(error -> org.assertj.core.api.Assertions.assertThat(((BusinessException) error).getStatus()).isEqualTo(400));
    }

    @Test
    void rejectsDuplicateEmail() {
        when(users.existsByOrganizationIdAndEmail(organization.getId(), "teacher@example.com")).thenReturn(true);
        assertThatThrownBy(() -> service.register("org", "teacher@example.com", "secret", "Teacher", UserRole.TEACHER, "code"))
                .isInstanceOf(BusinessException.class)
                .satisfies(error -> org.assertj.core.api.Assertions.assertThat(((BusinessException) error).getStatus()).isEqualTo(409));
    }

    @Test
    void teacherNeedsSignupCode() {
        for (String code : new String[] {null, "wrong", ""}) {
            assertThatThrownBy(() -> service.register("org", "t@example.com", "password1", "T", UserRole.TEACHER, code))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(error -> org.assertj.core.api.Assertions.assertThat(((BusinessException) error).getStatus()).isEqualTo(403));
        }
    }

    @Test
    void blankConfiguredCodeBlocksTeachers() {
        organization("");
        assertThatThrownBy(() -> service.register("org", "t@example.com", "password1", "T", UserRole.TEACHER, ""))
                .isInstanceOf(BusinessException.class)
                .satisfies(error -> org.assertj.core.api.Assertions.assertThat(((BusinessException) error).getStatus()).isEqualTo(403));
    }

    @Test
    void studentDoesNotNeedSignupCode() {
        when(encoder.encode("password1")).thenReturn("hash");
        when(users.save(any(User.class))).thenAnswer(i -> i.getArgument(0));
        service.register("org", "s@example.com", "password1", "S", UserRole.STUDENT, null);
    }

    @Test
    void rejectsInvalidPassword() {
        User user = new User(UUID.randomUUID(), organization.getId(), "student@example.com", "hash", "Student",
                UserRole.STUDENT, Instant.now());
        when(users.findByOrganizationIdAndEmail(organization.getId(), "student@example.com")).thenReturn(Optional.of(user));
        when(encoder.matches("bad", "hash")).thenReturn(false);
        assertThatThrownBy(() -> service.login("org", "student@example.com", "bad"))
                .isInstanceOf(BusinessException.class)
                .satisfies(error -> org.assertj.core.api.Assertions.assertThat(((BusinessException) error).getStatus()).isEqualTo(401));
    }

    /** An unknown account costs one BCrypt check, like a wrong password, so timing does not reveal it. */
    @Test
    void unknownAccountsStillRunBcrypt() {
        for (Runnable login : new Runnable[] {
                () -> service.platformLogin("nobody@example.com", "pw-unknown-1"),
                () -> service.login("org", "nobody@example.com", "pw-unknown-1"),
                () -> service.login("no-such-org", "nobody@example.com", "pw-unknown-1")}) {
            assertThatThrownBy(login::run).isInstanceOf(BusinessException.class)
                    .hasMessage("Invalid credentials");
        }
        verify(encoder, org.mockito.Mockito.times(3)).matches("pw-unknown-1", AuthService.DUMMY_HASH);
        // A malformed hash would be rejected without hashing, which is the timing gap again.
        org.assertj.core.api.Assertions.assertThat(new org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder()
                .matches("gradeflow-dummy-password", AuthService.DUMMY_HASH)).isTrue();
    }
}
