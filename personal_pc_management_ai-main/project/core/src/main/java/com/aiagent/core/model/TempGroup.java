package com.aiagent.core.model;

/** temp_group 행 */
public record TempGroup(
        Long id,
        long requestId,
        long batchId,
        long programId,
        String submissionId,
        String reasoning,
        int groupingRevision,
        SubmissionReviewStatus reviewStatus) {
}
