package com.aiagent.core.model;

/**
 * target 행. absolutePath는 내부 전용이며 외부로 제공할 때는 마스킹해야 한다.
 *
 * @param volumeId 대상을 확정할 때 확인한 저장 장치의 식별값. 모르면 null
 */
public record Target(
        Long id,
        Long parentId,
        String name,
        TargetType type,
        RegistrationStatus registrationStatus,
        Long createdRequestId,
        String absolutePath,
        String volumeId) {
}
