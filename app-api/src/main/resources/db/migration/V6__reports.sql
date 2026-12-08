CREATE TABLE reports (
    submission_id UUID PRIMARY KEY REFERENCES submissions (id),
    final_score   NUMERIC(3, 2) NOT NULL,
    body          JSONB         NOT NULL,
    created_at    TIMESTAMPTZ   NOT NULL
);
UPDATE submissions SET status = 'FAILED' WHERE status IN ('COMPILED', 'COMPILE_ERROR');
DROP TABLE compilation_results;
