ALTER TABLE submissions ADD COLUMN files JSONB;
UPDATE submissions SET files = jsonb_build_object('main.py', source_code);
ALTER TABLE submissions ALTER COLUMN files SET NOT NULL;
ALTER TABLE submissions DROP COLUMN source_code;

-- Only students are limited to one in-progress submission per assignment; admins are exempt.
ALTER TABLE submissions ADD COLUMN limited BOOLEAN NOT NULL DEFAULT FALSE;
UPDATE submissions s SET limited = EXISTS (
    SELECT 1 FROM users u WHERE u.id = s.student_id AND u.role = 'STUDENT');
-- Old development rows stuck in progress would break the index below.
UPDATE submissions SET status = 'FAILED' WHERE status IN ('QUEUED', 'RUNNING', 'RETRYING');
CREATE UNIQUE INDEX uq_submissions_in_progress ON submissions (student_id, assignment_id)
    WHERE limited AND status IN ('QUEUED', 'RUNNING', 'RETRYING');
