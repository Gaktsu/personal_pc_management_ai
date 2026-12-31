package com.aiagent.core.model;

import java.time.Instant;

/**
 * program_metadata 행: 최신 확정 설치 정보. installLocation은 내부 전용이며 외부로 제공할 때는 마스킹해야 한다.
 *
 * @param registrations 설치 목록에서 등록된 위치({@link ProgramRegistration#format}). 모르면 null
 */
public record ProgramMetadata(
        long programId,
        String version,
        String installLocation,
        InstallationStatus installationStatus,
        Instant collectedAt,
        String registrations) {
}
