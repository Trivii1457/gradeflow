package com.autograder.submissions;

import java.time.Instant;
import java.util.UUID;

/** Row of a listing; being a projection, the files JSON is never selected. */
public interface SubmissionSummary {
    UUID getId();

    UUID getStudentId();

    SubmissionStatus getStatus();

    Instant getCreatedAt();

    Instant getUpdatedAt();
}
