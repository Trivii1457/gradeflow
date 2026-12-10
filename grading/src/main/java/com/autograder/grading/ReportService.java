package com.autograder.grading;

import com.autograder.shared.contracts.Report;
import java.math.BigDecimal;
import java.util.Collection;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class ReportService {

    private final ReportRepository reports;

    public ReportService(ReportRepository reports) {
        this.reports = reports;
    }

    /** Replaces the report the submission already has; joins the caller's transaction. */
    @Transactional
    public void save(UUID submissionId, UUID organizationId, Report report) {
        reports.save(new ReportEntity(submissionId, organizationId, report));
    }

    /** Returns null when the submission has no report. A GRADED report never changes, so the cache needs no eviction. */
    @Cacheable(cacheNames = "reports", key = "#p0.toString()", unless = "#result == null")
    @Transactional(readOnly = true)
    public Report find(UUID submissionId) {
        return reports.findById(submissionId).map(ReportEntity::getBody).orElse(null);
    }

    /** Final score per submission that has a report; skips the cache on purpose, it is one cheap query per page. */
    @Transactional(readOnly = true)
    public Map<UUID, BigDecimal> scores(Collection<UUID> submissionIds) {
        if (submissionIds.isEmpty()) {
            return Map.of();
        }
        return reports.scores(submissionIds).stream()
                .collect(Collectors.toMap(r -> (UUID) r[0], r -> (BigDecimal) r[1]));
    }
}
