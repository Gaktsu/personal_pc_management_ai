package com.aiagent.core.model;

/** 그룹화 완료 보고의 검토 대상 */
public record GroupingReportTarget(
        long targetId,
        boolean ungrouped) {
}
