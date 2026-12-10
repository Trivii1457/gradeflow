package com.autograder.appapi;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.autograder.assignments.Course;
import com.autograder.assignments.CourseRepository;
import com.autograder.shared.AuthenticatedUser;
import com.autograder.shared.UserRole;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.RabbitMQContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/** The database itself keeps an organization's transactions inside that organization. */
@Testcontainers
@SpringBootTest
@TestPropertySource(properties = {"security.jwt.secret=test-secret-test-secret-test-secret-0123",
        "spring.datasource.hikari.maximum-pool-size=1"}) // one connection: a leaked setting would show up
class RowLevelSecurityIntegrationTest {

    @Container @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");

    @Container @ServiceConnection
    static RabbitMQContainer rabbit = new RabbitMQContainer("rabbitmq:3-management-alpine");

    @Autowired TransactionTemplate tx;
    @Autowired JdbcTemplate jdbc;
    @Autowired CourseRepository courses;

    record Org(UUID id, UUID teacher, UUID course) { }

    Org a;
    Org b;

    @BeforeEach
    void organizations() {
        a = organization();
        b = organization();
    }

    @AfterEach
    void logout() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void tenantTransactionSeesOnlyItsOrganization() {
        login(a);
        tx.executeWithoutResult(s -> {
            assertThat(courses.findAll()).extracting(Course::getId).containsExactly(a.course());
            assertThat(jdbc.queryForObject("select current_setting('role')", String.class))
                    .isEqualTo("gradeflow_tenant");
        });
    }

    @Test
    void insertIntoAnotherOrganizationIsRejected() {
        login(a);
        assertThatThrownBy(() -> tx.executeWithoutResult(s -> insertCourse(b.id(), b.teacher())))
                .rootCause().hasMessageContaining("violates row-level security policy for table \"courses\"");
        assertThat(jdbc.queryForObject("select count(*) from courses where organization_id = ?", Integer.class,
                b.id())).isEqualTo(1);
    }

    @Test
    void connectionIsCleanAfterTenantTransaction() {
        login(a);
        tx.executeWithoutResult(s -> courses.findAll());
        SecurityContextHolder.clearContext();

        tx.executeWithoutResult(s -> {
            assertThat(courses.findAll()).extracting(Course::getId).contains(a.course(), b.course());
            assertThat(jdbc.queryForObject("select current_setting('app.organization_id', true)", String.class))
                    .isEmpty();
            assertThat(jdbc.queryForObject("select current_setting('role')", String.class)).isEqualTo("none");
        });
    }

    @Test
    void platformAndWorkerPathsBypass() {
        tx.executeWithoutResult(s ->
                assertThat(courses.findAll()).extracting(Course::getId).contains(a.course(), b.course()));

        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                new AuthenticatedUser(UUID.randomUUID(), "owner@x.io", UserRole.PLATFORM_ADMIN, null, null), null,
                List.of()));
        tx.executeWithoutResult(s ->
                assertThat(courses.findAll()).extracting(Course::getId).contains(a.course(), b.course()));
    }

    @Test
    void failedTenantSetupReleasesTheConnection() {
        jdbc.execute("alter role gradeflow_tenant rename to gradeflow_tenant_off");
        try {
            login(a);
            assertThatThrownBy(() -> tx.executeWithoutResult(s -> courses.findAll()))
                    .hasMessageContaining("gradeflow_tenant");
            assertThat(TransactionSynchronizationManager.getResourceMap()).isEmpty();
        } finally {
            jdbc.execute("alter role gradeflow_tenant_off rename to gradeflow_tenant"); // hangs if the connection leaked
        }
        tx.executeWithoutResult(s -> assertThat(courses.findAll()).extracting(Course::getId).contains(a.course()));
    }

    private void login(Org org) {
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                new AuthenticatedUser(org.teacher(), "t@x.io", UserRole.TEACHER, org.id(), "slug"), null, List.of()));
    }

    /** Seeded as the table owner, outside any tenant transaction. */
    private Org organization() {
        UUID id = UUID.randomUUID();
        UUID teacher = UUID.randomUUID();
        jdbc.update("insert into organizations (id, name, slug, plan) values (?, 'Org', ?, 'BASIC')", id,
                "rls-" + id.toString().substring(0, 8));
        jdbc.update("insert into users (id, email, password_hash, full_name, role, created_at, organization_id) "
                + "values (?, 't@x.io', 'h', 'T', 'TEACHER', now(), ?)", teacher, id);
        return new Org(id, teacher, insertCourse(id, teacher));
    }

    private UUID insertCourse(UUID organization, UUID teacher) {
        UUID course = UUID.randomUUID();
        jdbc.update("insert into courses (id, name, invite_code, teacher_id, created_at, organization_id) "
                + "values (?, 'C', ?, ?, now(), ?)", course, course.toString().substring(0, 8), teacher, organization);
        return course;
    }
}
