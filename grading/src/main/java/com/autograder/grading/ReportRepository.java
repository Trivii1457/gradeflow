package com.autograder.grading;

import java.math.BigDecimal;
import java.util.Collection;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface ReportRepository extends JpaRepository<ReportEntity, UUID> {

    /** Rows of [submissionId, finalScore]; never reads the report body. */
    @Query("select r.submissionId, r.finalScore from ReportEntity r where r.submissionId in :ids")
    java.util.List<Object[]> scores(@Param("ids") Collection<UUID> ids);
}
