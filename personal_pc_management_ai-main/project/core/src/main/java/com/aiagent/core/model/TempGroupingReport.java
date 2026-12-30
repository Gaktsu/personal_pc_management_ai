package com.aiagent.core.model;

import java.time.Instant;

/** temp_grouping_report 행 */
public record TempGroupingReport(
        Long id,
        long requestId,
        long batchId,
        String submissionId,
        Instant submittedAt,
        int groupingRevision,
        ReportValidationStatus validationStatus) {
}
