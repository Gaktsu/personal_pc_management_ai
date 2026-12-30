package com.aiagent.core.model;

/** program_target 행: 확정 그룹의 구성원 */
public record ProgramTarget(
        long programId,
        long targetId,
        String reasoning,
        LinkValidity validityStatus) {
}
