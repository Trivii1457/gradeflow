package com.autograder.submissions;

import java.time.Instant;
import java.util.Collection;
import java.util.UUID;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

public interface SubmissionRepository extends JpaRepository<Submission, UUID> {

    /**
     * Moves a submission that is not finished yet; touches only status and updated_at, so a stale copy of
     * the row cannot overwrite anything. Returns 0 when it is already GRADED or FAILED (or missing).
     */
    @Transactional
    @Modifying
    @Query("update Submission s set s.status = :status, s.updatedAt = :now where s.id = :id "
            + "and s.status not in (com.autograder.submissions.SubmissionStatus.GRADED, "
            + "com.autograder.submissions.SubmissionStatus.FAILED)")
    int transition(@Param("id") UUID id, @Param("status") SubmissionStatus status, @Param("now") Instant now);

    /**
     * One conditional update: FAILED and QUEUED rows (QUEUED recovers a lost message), or RUNNING/RETRYING ones
     * not touched since staleBefore (a worker that died, or a recoverer that could not mark FAILED).
     */
    @Transactional
    @Modifying
    @Query("update Submission s set s.status = com.autograder.submissions.SubmissionStatus.QUEUED, "
            + "s.updatedAt = :now where s.id = :id and (s.status in (com.autograder.submissions.SubmissionStatus.FAILED, "
            + "com.autograder.submissions.SubmissionStatus.QUEUED) or (s.status in "
            + "(com.autograder.submissions.SubmissionStatus.RUNNING, com.autograder.submissions.SubmissionStatus.RETRYING) "
            + "and s.updatedAt < :staleBefore))")
    int requeue(@Param("id") UUID id, @Param("now") Instant now, @Param("staleBefore") Instant staleBefore);

    boolean existsByAssignmentIdAndStudentIdAndStatusIn(UUID assignmentId, UUID studentId,
                                                        Collection<SubmissionStatus> statuses);

    long countByOrganizationIdAndStatusIn(UUID organizationId, Collection<SubmissionStatus> statuses);

    Page<SubmissionSummary> findSummariesByAssignmentId(UUID assignmentId, Pageable page);

    Page<SubmissionSummary> findSummariesByAssignmentIdAndStudentId(UUID assignmentId, UUID studentId, Pageable page);
}
