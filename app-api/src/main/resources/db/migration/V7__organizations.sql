CREATE TABLE organizations (
    id             UUID PRIMARY KEY,
    name           VARCHAR(255) NOT NULL,
    slug           VARCHAR(40)  NOT NULL UNIQUE,
    plan           VARCHAR(20)  NOT NULL CHECK (plan IN ('BASIC', 'PRO')),
    requested_plan VARCHAR(20)  CHECK (requested_plan IN ('BASIC', 'PRO')),
    teacher_code   VARCHAR(12)  NOT NULL DEFAULT upper(substr(md5(random()::text), 1, 12)),
    active         BOOLEAN      NOT NULL DEFAULT TRUE,
    created_at     TIMESTAMPTZ  NOT NULL DEFAULT now()
);

-- Every existing row belongs to the first organization.
INSERT INTO organizations (id, name, slug, plan) VALUES (gen_random_uuid(), 'GradeFlow Demo', 'demo', 'PRO');

ALTER TABLE users ADD COLUMN organization_id UUID REFERENCES organizations (id);
ALTER TABLE courses ADD COLUMN organization_id UUID REFERENCES organizations (id);
ALTER TABLE course_enrollments ADD COLUMN organization_id UUID REFERENCES organizations (id);
ALTER TABLE assignments ADD COLUMN organization_id UUID REFERENCES organizations (id);
ALTER TABLE submissions ADD COLUMN organization_id UUID REFERENCES organizations (id);
ALTER TABLE reports ADD COLUMN organization_id UUID REFERENCES organizations (id);

UPDATE users SET organization_id = (SELECT id FROM organizations WHERE slug = 'demo');
UPDATE courses SET organization_id = (SELECT id FROM organizations WHERE slug = 'demo');
UPDATE course_enrollments SET organization_id = (SELECT id FROM organizations WHERE slug = 'demo');
UPDATE assignments SET organization_id = (SELECT id FROM organizations WHERE slug = 'demo');
UPDATE submissions SET organization_id = (SELECT id FROM organizations WHERE slug = 'demo');
UPDATE reports SET organization_id = (SELECT id FROM organizations WHERE slug = 'demo');

ALTER TABLE courses ALTER COLUMN organization_id SET NOT NULL;
ALTER TABLE course_enrollments ALTER COLUMN organization_id SET NOT NULL;
ALTER TABLE assignments ALTER COLUMN organization_id SET NOT NULL;
ALTER TABLE submissions ALTER COLUMN organization_id SET NOT NULL;
ALTER TABLE reports ALTER COLUMN organization_id SET NOT NULL;

-- Only the platform owner has no organization.
ALTER TABLE users DROP CONSTRAINT users_role_check;
ALTER TABLE users ADD CONSTRAINT users_role_check
    CHECK (role IN ('ADMIN', 'TEACHER', 'STUDENT', 'PLATFORM_ADMIN'));
ALTER TABLE users ADD CONSTRAINT ck_users_organization CHECK ((role = 'PLATFORM_ADMIN') = (organization_id IS NULL));

-- An email is unique per organization; NULLs are distinct in UNIQUE, so owner emails need their own index.
ALTER TABLE users DROP CONSTRAINT users_email_key;
ALTER TABLE users ADD CONSTRAINT uq_users_organization_email UNIQUE (organization_id, email);
CREATE UNIQUE INDEX uq_users_platform_email ON users (email) WHERE organization_id IS NULL;

-- users is served by uq_users_organization_email, whose first column is organization_id.
CREATE INDEX idx_courses_organization ON courses (organization_id);
CREATE INDEX idx_enrollments_organization ON course_enrollments (organization_id);
CREATE INDEX idx_assignments_organization ON assignments (organization_id);
CREATE INDEX idx_submissions_organization ON submissions (organization_id);
CREATE INDEX idx_reports_organization ON reports (organization_id);
