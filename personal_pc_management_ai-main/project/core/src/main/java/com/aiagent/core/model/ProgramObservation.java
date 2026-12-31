package com.aiagent.core.model;

import java.time.Instant;

/**
 * temp_program_observation 행: 현재 요청에서 관찰한 설치 정보.
 * installLocation은 내부 전용이며 외부로 제공할 때는 마스킹해야 한다.
 *
 * @param collectedAt 조회한 시각. 등록된 출처를 조회하지 못했으면 null
 * @param registrations 설치 목록에서 등록된 위치({@link ProgramRegistration#format}). 모르면 null
 */
public record ProgramObservation(
        long requestId,
        long programId,
        String version,
        String installLocation,
        InstallationStatus installationStatus,
        Instant collectedAt,
        String registrations,
        ProgramChangeStatus changeStatus) {
}
