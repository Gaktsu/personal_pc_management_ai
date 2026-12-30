package com.aiagent.core.model;

import java.util.Set;

/** 임시 그룹의 구성원과 역할 */
public record TempGroupMember(
        long targetId,
        boolean reanalysisRequired,
        Set<ProgramTargetRole> roles) {
}
