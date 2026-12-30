package com.aiagent.core.model;

/** request_target 행 */
public record RequestTarget(
        long requestId,
        long targetId,
        RequestScope scopeType,
        TargetAnalysisStatus analysisStatus,
        boolean reanalysisRequired,
        String failureReason) {
}
