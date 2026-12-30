package com.aiagent.core.model;

import java.time.Instant;

/** temp_program_observation 행: 현재 요청에서 관찰한 설치 정보 */
public record ProgramObservation(
        long requestId,
        long programId,
        String version,
        String installLocation,
        InstallationStatus installationStatus,
        Instant collectedAt) {
}
