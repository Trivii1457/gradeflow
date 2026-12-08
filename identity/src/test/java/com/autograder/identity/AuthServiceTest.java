package com.autograder.identity;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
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
    @Mock PasswordEncoder encoder;
    @Mock JwtTokenService tokens;

    AuthService service;

    @BeforeEach
    void setUp() {
        service = new AuthService(users, encoder, tokens, "code");
    }

    @Test
    void rejectsAdminSelfRegistration() {
        assertThatThrownBy(() -> service.register("admin@example.com", "secret", "Admin", UserRole.ADMIN, null))
                .isInstanceOf(BusinessException.class)
                .satisfies(error -> org.assertj.core.api.Assertions.assertThat(((BusinessException) error).getStatus()).isEqualTo(400));
    }

    @Test
    void rejectsDuplicateEmail() {
        when(users.existsByEmail("teacher@example.com")).thenReturn(true);
        assertThatThrownBy(() -> service.register("teacher@example.com", "secret", "Teacher", UserRole.TEACHER, "code"))
                .isInstanceOf(BusinessException.class)
                .satisfies(error -> org.assertj.core.api.Assertions.assertThat(((BusinessException) error).getStatus()).isEqualTo(409));
    }

    @Test
    void teacherNeedsSignupCode() {
        for (String code : new String[] {null, "wrong", ""}) {
            assertThatThrownBy(() -> service.register("t@example.com", "password1", "T", UserRole.TEACHER, code))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(error -> org.assertj.core.api.Assertions.assertThat(((BusinessException) error).getStatus()).isEqualTo(403));
        }
    }

    @Test
    void blankConfiguredCodeBlocksTeachers() {
        for (String configured : new String[] {"", "   "}) {
            AuthService blank = new AuthService(users, encoder, tokens, configured);
            assertThatThrownBy(() -> blank.register("t@example.com", "password1", "T", UserRole.TEACHER, configured))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(error -> org.assertj.core.api.Assertions.assertThat(((BusinessException) error).getStatus()).isEqualTo(403));
        }
    }

    @Test
    void studentDoesNotNeedSignupCode() {
        when(encoder.encode("password1")).thenReturn("hash");
        when(users.save(any(User.class))).thenAnswer(i -> i.getArgument(0));
        service.register("s@example.com", "password1", "S", UserRole.STUDENT, null);
    }

    @Test
    void rejectsInvalidPassword() {
        User user = new User(UUID.randomUUID(), "student@example.com", "hash", "Student", UserRole.STUDENT, Instant.now());
        when(users.findByEmail("student@example.com")).thenReturn(Optional.of(user));
        when(encoder.matches("bad", "hash")).thenReturn(false);
        assertThatThrownBy(() -> service.login("student@example.com", "bad"))
                .isInstanceOf(BusinessException.class)
                .satisfies(error -> org.assertj.core.api.Assertions.assertThat(((BusinessException) error).getStatus()).isEqualTo(401));
    }
}
