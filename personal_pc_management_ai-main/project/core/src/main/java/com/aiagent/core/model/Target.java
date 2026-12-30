package com.aiagent.core.model;

/** target 행. absolutePath는 내부 전용이며 외부로 제공할 때는 마스킹해야 한다. */
public record Target(
        Long id,
        Long parentId,
        String name,
        TargetType type,
        RegistrationStatus registrationStatus,
        Long createdRequestId,
        String absolutePath) {
}
