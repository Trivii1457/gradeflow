package com.autograder.grading;

import com.autograder.shared.contracts.Report;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

@Entity
@Table(name = "reports")
public class ReportEntity {

    @Id
    @Column(name = "submission_id")
    private UUID submissionId;

    @Column(name = "organization_id", nullable = false)
    private UUID organizationId;

    @Column(name = "final_score", nullable = false, precision = 3, scale = 2)
    private BigDecimal finalScore;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(nullable = false)
    private Report body;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    protected ReportEntity() {
    }

    ReportEntity(UUID submissionId, UUID organizationId, Report report) {
        this.submissionId = submissionId;
        this.organizationId = organizationId;
        this.finalScore = report.finalScore();
        this.body = report;
        this.createdAt = Instant.now();
    }

    Report getBody() {
        return body;
    }
}
