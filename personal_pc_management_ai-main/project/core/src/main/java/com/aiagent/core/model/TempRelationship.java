package com.aiagent.core.model;

/** temp_relationship 행 */
public record TempRelationship(
        Long id,
        long requestId,
        long batchId,
        String submissionId,
        String relationshipKey,
        String relationshipType,
        String reasoning,
        int groupingRevision,
        SubmissionReviewStatus reviewStatus) {
}
