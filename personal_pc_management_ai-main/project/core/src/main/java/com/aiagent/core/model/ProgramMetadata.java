package com.aiagent.core.model;

import java.time.Instant;

/** program_metadata 행: 최신 확정 설치 정보 */
public record ProgramMetadata(
        long programId,
        String version,
        String installLocation,
        InstallationStatus installationStatus,
        Instant collectedAt) {
}
