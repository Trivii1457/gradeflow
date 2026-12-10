# GradeFlow SaaS Multitenant Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Turn GradeFlow into a multi-organization SaaS: organizations with their own users and data, sessions scoped to one organization, BASIC/PRO course limits, an owner panel, and database-enforced isolation.

**Architecture:** `organization_id` on every tenant table plus tenant-scoped service checks (404 for other organizations), with PostgreSQL row-level security as a second line: each transaction of an organization user runs as the `gradeflow_tenant` role with `app.organization_id` set locally. The owner (`PLATFORM_ADMIN`) has no organization and uses its own endpoints.

**Tech Stack:** Java 21, Spring Boot 3.5.6, Spring Data JPA, Flyway, PostgreSQL 16/18, jjwt, Testcontainers, Redis cache, RabbitMQ.

**Spec:** `docs/superpowers/specs/2026-12-10-saas-multitenant-design.md`

## Global Constraints

- The user commits by hand: never stage, commit or push. Never read `.env`.
- Plans: `BASIC` = 4 courses, `PRO` = 15 courses. Over the limit: HTTP **402**, detail `Plan BASIC allows at most 4 courses` (or `Plan PRO allows at most 15 courses`).
- Roles: `ADMIN` (organization admin), `TEACHER`, `STUDENT`, `PLATFORM_ADMIN` (owner, `organization_id` null).
- Existing data goes to organization name `GradeFlow Demo`, slug `demo`, plan `PRO`.
- Slug: trimmed, lowercased, regex `^[a-z0-9](?:[a-z0-9-]{1,38}[a-z0-9])$`; reserved: `admin`, `api`, `app`, `platform`, `www`.
- A resource of another organization answers **404** with the same detail as a missing one.
- Token claims: `org` (organization id) and `orgSlug`; a token of a non-platform role without `org` is rejected with 401.
- Env: `TEACHER_SIGNUP_CODE` is removed; `PLATFORM_ADMIN_EMAIL` and `PLATFORM_ADMIN_PASSWORD` are added to app-api (both optional; owner account created or its password updated at startup when both are set).
- DB role `gradeflow_tenant` (NOLOGIN); per-transaction settings `role` and `app.organization_id`, both set with `set_config(..., true)` (transaction-local).
- Error texts in English, as today (they are part of the contract). Flyway migrations are new files only; V1 to V6 are never edited.
- Ponytail: smallest change that fully works; reuse existing patterns (`BusinessException`, records in controllers, `GlobalExceptionHandler`).

## Review Focus

1. Tokens issued before this release (no `org` claim) must get 401, not access with a null organization. Test in Task 1.
2. The same email registered in two organizations gives two independent accounts; login with each slug returns the right one. Test in Task 1.
3. A course invite code from organization A used by a student of organization B answers 404 and creates nothing. Test in Task 2.
4. Two course creations racing at the plan limit must not exceed it: lock the organization row (`SELECT ... FOR UPDATE`) before counting. Test the sequential limit in Task 2.
5. A pooled connection must never keep the tenant role or organization of a previous request: after a tenant transaction, a non-tenant transaction on the same pool sees all rows. Test in Task 3.

---

### Task 1: Organizations, sessions and data ownership

**Files:**
- Create: `app-api/src/main/resources/db/migration/V7__organizations.sql`
- Create: `identity/src/main/java/com/autograder/identity/Organization.java`, `OrganizationRepository.java`, `Plan.java` (enum `BASIC(4)`, `PRO(15)` with `int maxCourses()`)
- Create: `app-api/src/main/java/com/autograder/appapi/OrganizationController.java` (signup + public plans)
- Modify: `shared-kernel/.../UserRole.java` (add `PLATFORM_ADMIN`), `shared-kernel/.../AuthenticatedUser.java`
- Modify: `identity/.../User.java`, `JwtTokenService.java`, `AuthService.java`
- Modify: `assignments/.../Course.java`, `CourseEnrollment.java`, `Assignment.java`, `CourseService.java` (pass organization through only)
- Modify: `submissions/.../Submission.java`, `SubmissionService.java`; `grading/.../ReportEntity.java`, `ReportService.java`; `evaluation-orchestrator/.../EvaluationService.java`
- Modify: `app-api/.../AuthController.java`, `MeController.java`, `SecurityConfig.java`, `JwtAuthenticationFilter.java`, `application.yml`; `.env.example`
- Test: `app-api/src/test/.../OrganizationAuthIntegrationTest.java`, update `MigrationUpgradeTest`, `SubmissionApiIntegrationTest`, `ReportApiIntegrationTest`, `identity/.../AuthServiceTest`, worker and orchestrator tests

**Interfaces:**
- Produces: `record AuthenticatedUser(UUID userId, String email, UserRole role, UUID organizationId, String organizationSlug)` (organization fields null only for `PLATFORM_ADMIN`).
- Produces: `Organization` entity (`id, name, slug, plan, requestedPlan, teacherCode, active, createdAt`) and `OrganizationRepository` with `Optional<Organization> findBySlug(String)`, `boolean existsBySlug(String)`, and `@Lock(PESSIMISTIC_WRITE) Optional<Organization> findForUpdateById(UUID)` (used by Task 2).
- Produces: `getOrganizationId()` on `User`, `Course`, `CourseEnrollment`, `Assignment`, `Submission`, `ReportEntity`; constructors take `UUID organizationId` as a new first argument after `id` (Submission: first argument).
- Produces: `ReportService.save(UUID submissionId, UUID organizationId, Report report)`.
- Produces: `AuthService.signup(String organizationName, String slug, Plan plan, String email, String password, String fullName) -> AuthResult`, `login(String slug, String email, String password)`, `register(String slug, String email, String password, String fullName, UserRole role, String teacherCode)`, `platformLogin(String email, String password)`.

- [ ] **Step 1: Write the migration test.** Extend `MigrationUpgradeTest`: a V6 database with users, two courses, enrollments, assignments, submissions and a report migrates to latest; then `organizations` has exactly one row (`demo`, `GradeFlow Demo`, `PRO`, `active`, non-blank `teacher_code`), every row of `users, courses, course_enrollments, assignments, submissions, reports` has that `organization_id`, `organization_id` is NOT NULL on the five non-user tables, and inserting a second user with the same email in another organization succeeds while a duplicate in the same organization fails.
- [ ] **Step 2: Write the API tests** in `OrganizationAuthIntegrationTest`:
  - `signupCreatesOrganizationAndAdminSession`: `POST /api/v1/organizations` `{organizationName:"Colegio Uno", slug:"Colegio-Uno ", plan:"BASIC", email, password, fullName}` → 201 with `accessToken`, `user.role == "ADMIN"`, `organization.slug == "colegio-uno"`, `organization.plan == "BASIC"`, `organization.requestedPlan == null`.
  - `choosingProStartsBasicWithRequest`: plan `PRO` → `plan == "BASIC"`, `requestedPlan == "PRO"`.
  - `slugRules`: taken slug → 409 `Organization slug already taken`; `api`, `ab`, `-abc` → 400.
  - `teacherNeedsTheOrganizationCode`: register TEACHER in org A with org B's code → 403 `Invalid teacher signup code`; with A's code (read from DB in the test; the admin endpoint arrives in Task 4) → 201.
  - `sameEmailInTwoOrganizationsIsTwoAccounts`: same email registered in A and B with different passwords; each login with its slug returns a token whose `/api/v1/me` shows that organization.
  - `loginWithUnknownOrganizationIs401`: detail `Invalid credentials`.
  - `tokenWithoutOrganizationClaimIs401`: a token for a TEACHER built with the test JWT secret and no `org` claim → `/api/v1/me` 401.
  - `publicPlans`: `GET /api/v1/public/plans` without token → `[{"code":"BASIC","maxCourses":4},{"code":"PRO","maxCourses":15}]`.
  - `meShowsOrganization`: `/api/v1/me` → `organizationId`, `organizationSlug`.
- [ ] **Step 3: Run them; expect compile failures or FAIL.** `./gradlew :app-api:test --tests '*OrganizationAuth*' --tests '*MigrationUpgrade*'`
- [ ] **Step 4: Implement V7.** Create `organizations` (`teacher_code` default `upper(substr(md5(random()::text), 1, 12))`), insert `demo`, add `organization_id uuid references organizations(id)` to the six tables, backfill with the demo id, set NOT NULL on all but `users`, add `CHECK ((role = 'PLATFORM_ADMIN') = (organization_id IS NULL))` on users (and extend the role CHECK), replace the email unique constraint with `UNIQUE (organization_id, email)` plus a unique index on `email` where `organization_id IS NULL`, and index `organization_id` on every table.
- [ ] **Step 5: Implement the entities, `AuthService`, controllers and token.** Signup and register validate the slug and the request fields like today's register (`@Size`, `@Email`, 72-byte password). `teacherCode` comparison stays constant-time. JWT adds `org` and `orgSlug`; `parse` throws `IllegalArgumentException` when a non-platform role has no `org`. `POST /api/v1/organizations` and `/api/v1/public/**` are `permitAll`. Remove `security.teacher-signup-code` from config, tests and `.env.example`; add `PLATFORM_ADMIN_EMAIL=` and `PLATFORM_ADMIN_PASSWORD=` to `.env.example`. Every creation path stores the creator's organization: course and assignment from the user, enrollment from the course, submission from the assignment, report from the submission.
- [ ] **Step 6: Update the existing tests** to sign up an organization and register with its slug (one helper per test class). Keep every existing assertion.
- [ ] **Step 7: Run the whole build.** `./gradlew build -Dapi.version=1.44` → BUILD SUCCESSFUL.

### Task 2: Tenant scoping and plan limits

**Files:**
- Modify: `assignments/.../CourseService.java`, `CourseRepository.java`, `CourseEnrollmentRepository.java`, `AssignmentRepository.java`
- Modify: `submissions/.../SubmissionService.java`, `SubmissionRepository.java`
- Modify: `app-api/.../SubmissionController.java` (student names only from the same organization)
- Test: `app-api/src/test/.../TenantIsolationIntegrationTest.java`, `assignments/.../CourseServiceTest.java`

**Interfaces:**
- Consumes: Task 1 `AuthenticatedUser.organizationId()`, `getOrganizationId()` getters, `OrganizationRepository.findForUpdateById`, `Plan.maxCourses()`.
- Produces: `CourseRepository.countByOrganizationId(UUID)`, `findByOrganizationId(UUID)`, `findByInviteCodeAndOrganizationId(String, UUID)`.

- [ ] **Step 1: Write `TenantIsolationIntegrationTest`.** Two organizations A and B, each with an admin, a teacher, a student, a course, an assignment with cases and rubric, and a submission. Assert, with B's users against A's ids:
  - `GET /courses` lists only B's courses for B's ADMIN, TEACHER and STUDENT.
  - `GET /courses/{A}/assignments`, `GET /assignments/{A}`, `PUT /assignments/{A}/test-cases`, `PUT /assignments/{A}/rubric`, `POST /courses/{A}/assignments`, `POST /assignments/{A}/submissions`, `GET /assignments/{A}/submissions`, `GET /submissions/{A}`, `GET /submissions/{A}/report`, `POST /submissions/{A}/retry` → all 404.
  - `POST /courses/join` with A's invite code by B's student → 404 `Course not found`, and no enrollment row is created.
  - B's ADMIN sees B's submissions and reports, never A's.
- [ ] **Step 2: Write `planLimit`.** A BASIC organization creates 4 courses; the 5th → 402 `Plan BASIC allows at most 4 courses`. After setting the plan to PRO in the DB, the 5th succeeds. Same for PRO at 15 → 402 `Plan PRO allows at most 15 courses`.
- [ ] **Step 3: Run; expect FAIL.**
- [ ] **Step 4: Implement the scoping.** `CourseService.course(...)`, `findAssignment(...)` and `SubmissionService.get(...)` take the caller and answer 404 (`Course not found`, `Assignment not found`, `Submission not found`) when the organization differs. `ADMIN` scope becomes "everything in my organization". `createCourse` locks the organization with `findForUpdateById`, counts its courses and throws `BusinessException(402, "Plan " + plan + " allows at most " + max + " courses")`. `GlobalExceptionHandler` already maps any `BusinessException` status; check that 402 gets its problem title.
- [ ] **Step 5: Run the whole build;** expect BUILD SUCCESSFUL.

### Task 3: Database isolation with row-level security

**Files:**
- Create: `app-api/src/main/resources/db/migration/V8__row_level_security.sql`
- Create: `app-api/src/main/java/com/autograder/appapi/TenantTransactionManager.java` (+ bean in an existing config class)
- Test: `app-api/src/test/.../RowLevelSecurityIntegrationTest.java`

**Interfaces:**
- Consumes: Task 1 schema and `AuthenticatedUser` in the Spring Security context.
- Produces: nothing new for other tasks; every transaction started while an organization user is authenticated runs as `gradeflow_tenant` with `app.organization_id`.

- [ ] **Step 1: Write the tests.**
  - `tenantTransactionSeesOnlyItsOrganization`: with org A's user in the security context, `courseRepository.findAll()` inside a transaction returns only A's courses although B's exist; `current_setting('role')` is `gradeflow_tenant`.
  - `insertIntoAnotherOrganizationIsRejected`: in A's tenant transaction, a native insert of a course with B's `organization_id` fails with a row-level security violation.
  - `connectionIsCleanAfterTenantTransaction` (Review Focus 5): pool max size 1 in this test (`spring.datasource.hikari.maximum-pool-size=1`); after a tenant transaction, a transaction without an authenticated user sees A's and B's courses and `current_setting('app.organization_id', true)` is empty.
  - `platformAndWorkerPathsBypass`: without a user, a transaction sees all rows (the worker path).
- [ ] **Step 2: Run; expect FAIL.**
- [ ] **Step 3: Implement V8.** Create the role only if missing (`DO` block), grant it to `current_user`, grant `SELECT, INSERT, UPDATE, DELETE` on the seven data tables to it, enable RLS on `organizations` (policy on `id`) and the six tables (policy on `organization_id`), all comparing to `NULLIF(current_setting('app.organization_id', true), '')::uuid`, with `USING` and `WITH CHECK`.
- [ ] **Step 4: Implement `TenantTransactionManager extends JpaTransactionManager`.** After `super.doBegin`, if the current principal has an organization, run on the transaction's connection: `select set_config('app.organization_id', ?, true), set_config('role', 'gradeflow_tenant', true)`. Register it as the `transactionManager` bean of app-api only; the worker keeps the default.
- [ ] **Step 5: Run the whole build.** All previous API tests must still pass with RLS active.

### Task 4: Organization admin and owner panel

**Files:**
- Create: `identity/.../OrganizationService.java`, `PlatformAdminBootstrap.java` (`ApplicationRunner`)
- Create: `app-api/.../OrganizationAdminController.java`, `PlatformController.java`
- Modify: `JwtAuthenticationFilter.java` (suspended organization), `AuthService.java` (suspended on login and register), `application.yml` (`platform.admin.email`, `platform.admin.password`)
- Test: `app-api/src/test/.../OrganizationAdminIntegrationTest.java`, `PlatformIntegrationTest.java`

**Interfaces:**
- Consumes: Tasks 1 and 2.
- Produces: the endpoints of spec 5.5 and 5.6, exactly:
  - `GET /api/v1/organization` → `{id, name, slug, plan, requestedPlan, maxCourses, courses, teacherCode, active}` (ADMIN only, else 403 `Insufficient permissions`).
  - `POST /api/v1/organization/teacher-code` → `{teacherCode}`.
  - `GET /api/v1/organization/members?role=` → `[{id, email, fullName, role, createdAt}]`.
  - `PUT /api/v1/organization/plan-request` `{plan}` → organization view; requesting the current plan clears the request.
  - `GET /api/v1/platform/summary` → `{organizations, users, courses, submissions, pendingPlanRequests}`.
  - `GET /api/v1/platform/organizations` → `[{id, name, slug, plan, requestedPlan, active, createdAt, admins, teachers, students, courses, submissions}]`.
  - `PUT /api/v1/platform/organizations/{id}/plan` `{plan}` → organization row (request cleared).
  - `PUT /api/v1/platform/organizations/{id}/active` `{active}` → organization row.
  - `POST /api/v1/auth/platform/login` `{email, password}` → session with `user.role == "PLATFORM_ADMIN"` and no organization.

- [ ] **Step 1: Write the tests.**
  - Admin: reads its organization with `courses` usage; rotating the code makes the old one fail (403) and the new one work; members filter by role; plan request appears in the owner list; TEACHER and STUDENT get 403 on every `/organization` endpoint.
  - Owner: with `platform.admin.email/password` set in the test properties, platform login works and an organization login with those credentials does not; summary counts match; list shows usage per organization; setting PRO lifts the limit (5th course OK); suspending makes login 403 `Organization is suspended`, register 403, and an existing token 401 on `/api/v1/me`; reactivating restores login; organization users get 403 on `/platform/**`; changing `platform.admin.password` and restarting is out of test scope, but the bootstrap updates the hash when it differs (unit test on the runner).
- [ ] **Step 2: Run; expect FAIL.**
- [ ] **Step 3: Implement.** The filter loads the organization's `active` flag by primary key on each request (no cache: one indexed lookup). Platform endpoints run without tenant context (owner path) and check `PLATFORM_ADMIN` in the service.
- [ ] **Step 4: Run the whole build;** expect BUILD SUCCESSFUL.

### Task 5: Contract, frontend document and operations

**Files:**
- Modify: `api-contract/openapi.yaml` (version 1.1.0), `docs/frontend-integration.md`, `README.md`, `docs/architecture.md`, `docs/deploy-railway.md`, `scripts/smoke.sh`

**Interfaces:**
- Consumes: the endpoints and errors of Tasks 1 to 4, verified against a running app-api.

- [ ] **Step 1: openapi.yaml.** Every new and changed endpoint, schema, status code and error; `npx @redocly/cli lint api-contract/openapi.yaml` with 0 errors.
- [ ] **Step 2: frontend-integration.md.** Two applications: the **public sales page** (what GradeFlow is, how it works in three steps, both plans with their course limit from `GET /public/plans`, prices as a placeholder the owner fills, call to action to sign up) and the **work app**. New sections: organization signup, login per organization with route `/o/{slug}/login` and how the app remembers the last slug, organization admin screens, owner panel screens, plan limit and upgrade request, suspended organization, re-login after this release (old tokens 401), and the new errors with Spanish texts. Update the endpoint map, the session section and the complete example (section 9) to start with an organization signup; run the example against a local app-api.
- [ ] **Step 3: README, architecture, deploy guide.** Variables (`PLATFORM_ADMIN_EMAIL`, `PLATFORM_ADMIN_PASSWORD`; `TEACHER_SIGNUP_CODE` removed), the isolation design in a few lines, the deployment order (api and worker together), and how the owner signs in.
- [ ] **Step 4: smoke.sh.** Reads no signup code: signs up a fresh organization, registers the teacher with the code from `GET /organization`, runs the current flow, then signs up a second organization and checks that its admin gets 404 on the first organization's submission. Run it against a local stack with a simulated or real worker.

### Task 6: Deployment (controller only)

- [ ] After the user commits, pushes and syncs the fork: set `PLATFORM_ADMIN_EMAIL` and `PLATFORM_ADMIN_PASSWORD` on app-api, delete `TEACHER_SIGNUP_CODE`, let api and worker deploy, then check health, migrations V7 and V8 in the logs, `bash scripts/smoke.sh <url>`, the sample users with slug `demo`, the owner panel, and that no VM is left running.
