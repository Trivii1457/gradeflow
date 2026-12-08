package com.autograder.appapi;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/** A database that already has data at V4 must survive V5 and V6 (developers upgrade in place). */
@Testcontainers
class MigrationUpgradeTest {

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");

    private static final String STUDENT = "00000000-0000-0000-0000-000000000001";
    private static final String ADMIN = "00000000-0000-0000-0000-000000000002";
    private static final String COURSE = "00000000-0000-0000-0000-0000000000c1";
    private static final String ASSIGNMENT = "00000000-0000-0000-0000-0000000000a1";

    private Flyway flyway(String target) {
        return Flyway.configure()
                .dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
                .locations("classpath:db/migration").target(target).load();
    }

    @Test
    void migratesV4DataToLatest() {
        flyway("4").migrate();
        JdbcTemplate jdbc = new JdbcTemplate(new DriverManagerDataSource(
                postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword()));
        seed(jdbc);

        flyway("latest").migrate();

        Map<String, Map<String, Object>> byId = new java.util.HashMap<>();
        jdbc.queryForList("SELECT id::text AS id, status, limited, files::text AS files FROM submissions")
                .forEach(r -> byId.put((String) r.get("id"), r));
        assertThat(byId).hasSize(5);
        // in-progress rows are closed so the unique index can be created; every old row keeps its code in main.py
        assertThat(byId.values()).extracting(r -> r.get("status")).containsOnly("FAILED");
        assertThat(byId.values()).extracting(r -> r.get("files").toString().replace(" ", ""))
                .allMatch(f -> f.startsWith("{\"main.py\":\"print("));
        assertThat(byId.get(sub(1)).get("limited")).isEqualTo(true);
        assertThat(byId.get(sub(2)).get("limited")).isEqualTo(true);
        assertThat(byId.get(sub(3)).get("limited")).isEqualTo(false); // admin
        assertThat(jdbc.queryForObject("SELECT to_regclass('compilation_results')::text", String.class)).isNull();
        assertThat(jdbc.queryForObject("SELECT to_regclass('reports')::text", String.class)).isEqualTo("reports");

        // the index exists and enforces one in-progress submission per limited student and assignment
        List<String> indexes = jdbc.queryForList(
                "SELECT indexdef FROM pg_indexes WHERE indexname = 'uq_submissions_in_progress'", String.class);
        assertThat(indexes).hasSize(1);
        insertLimited(jdbc, sub(10), "QUEUED");
        org.junit.jupiter.api.Assertions.assertThrows(org.springframework.dao.DuplicateKeyException.class,
                () -> insertLimited(jdbc, sub(11), "RUNNING"));
    }

    private static String sub(int n) {
        return "10000000-0000-0000-0000-0000000000%02d".formatted(n);
    }

    private static void insertLimited(JdbcTemplate jdbc, String id, String status) {
        jdbc.update("INSERT INTO submissions (id, assignment_id, student_id, status, files, limited, created_at, updated_at)"
                + " VALUES (?::uuid, ?::uuid, ?::uuid, ?, '{\"main.py\":\"x\"}'::jsonb, TRUE, now(), now())",
                id, ASSIGNMENT, STUDENT, status);
    }

    private static void seed(JdbcTemplate jdbc) {
        jdbc.update("INSERT INTO users VALUES (?::uuid, 's@x.io', 'h', 'Stu', 'STUDENT', now())", STUDENT);
        jdbc.update("INSERT INTO users VALUES (?::uuid, 'a@x.io', 'h', 'Adm', 'ADMIN', now())", ADMIN);
        jdbc.update("INSERT INTO courses (id, name, invite_code, teacher_id, created_at)"
                + " VALUES (?::uuid, 'C', 'ABCD1234', ?::uuid, now())", COURSE, ADMIN);
        jdbc.update("INSERT INTO assignments (id, title, language, created_at, course_id)"
                + " VALUES (?::uuid, 'A', 'PYTHON', now(), ?::uuid)", ASSIGNMENT, COURSE);
        // V4 had no unique index, so one student could have two submissions in progress
        sub4(jdbc, 1, STUDENT, "QUEUED");
        sub4(jdbc, 2, STUDENT, "RUNNING");
        sub4(jdbc, 3, ADMIN, "RETRYING");
        sub4(jdbc, 4, STUDENT, "COMPILED");
        sub4(jdbc, 5, STUDENT, "COMPILE_ERROR");
        jdbc.update("INSERT INTO compilation_results VALUES (gen_random_uuid(), ?::uuid, 'SUCCESS', 0, 'ok', '', 12, now())", sub(4));
        jdbc.update("INSERT INTO compilation_results VALUES (gen_random_uuid(), ?::uuid, 'ERROR', 1, '', 'SyntaxError', 9, now())", sub(5));
    }

    private static void sub4(JdbcTemplate jdbc, int n, String student, String status) {
        jdbc.update("INSERT INTO submissions (id, assignment_id, source_code, status, created_at, updated_at, student_id)"
                + " VALUES (?::uuid, ?::uuid, ?, ?, now(), now(), ?::uuid)",
                sub(n), ASSIGNMENT, "print(" + n + ")", status, student);
    }
}
