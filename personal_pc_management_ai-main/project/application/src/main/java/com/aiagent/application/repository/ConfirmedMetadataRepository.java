package com.aiagent.application.repository;

import static com.aiagent.core.database.SqlValues.params;

import com.aiagent.core.model.ProgramMetadata;
import com.aiagent.core.model.TargetMetadata;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** 최신 확정 메타데이터와 설치 정보의 갱신. */
@Repository
public class ConfirmedMetadataRepository {

    private final JdbcTemplate jdbc;

    public ConfirmedMetadataRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * 대상의 확정 메타데이터를 저장한다. 이미 있으면 대체한다.
     *
     * @param m 저장할 메타데이터. 관찰 범위는 COMPLETE 또는 PROTECTED_EXCLUDED만 허용된다
     */
    public void saveTarget(TargetMetadata m) {
        // 처음이면 추가하고, 같은 대상의 행이 이미 있으면(ON CONFLICT) 그 행을 수정한다(DO UPDATE SET).
        // excluded는 방금 넣으려던 새 값을 뜻한다. 예: size_bytes = excluded.size_bytes는 기존 용량을 새 용량으로 바꾼다.
        jdbc.update("""
                INSERT INTO target_metadata (target_id, modified_at, protection_status, collected_at,
                    excluded_protected_count, coverage_hash, metadata_hash, size_bytes, direct_metadata_hash, coverage_status)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (target_id) DO UPDATE SET
                    modified_at = excluded.modified_at, protection_status = excluded.protection_status,
                    collected_at = excluded.collected_at, excluded_protected_count = excluded.excluded_protected_count,
                    coverage_hash = excluded.coverage_hash, metadata_hash = excluded.metadata_hash,
                    size_bytes = excluded.size_bytes, direct_metadata_hash = excluded.direct_metadata_hash,
                    coverage_status = excluded.coverage_status""",
                params(m.targetId(), m.modifiedAt(), m.protectionStatus(), m.collectedAt(), m.excludedProtectedCount(),
                        m.coverageHash(), m.metadataHash(), m.sizeBytes(), m.directMetadataHash(), m.coverageStatus()));
    }

    /**
     * 대상의 확정 메타데이터를 삭제한다. 대상 자체는 삭제하지 않는다.
     *
     * @param targetId 대상 ID
     * @return 삭제했으면 true. 메타데이터가 없으면 false
     */
    public boolean deleteTarget(long targetId) {
        // 대상의 확정 메타데이터를 삭제한다.
        return jdbc.update("DELETE FROM target_metadata WHERE target_id = ?", targetId) == 1;
    }

    /**
     * 프로그램의 확정 설치 정보를 저장한다. 이미 있으면 대체한다.
     *
     * @param m 저장할 설치 정보
     */
    public void saveProgram(ProgramMetadata m) {
        // 처음이면 추가하고, 같은 프로그램의 행이 이미 있으면(ON CONFLICT) 그 행을 수정한다.
        // excluded는 방금 넣으려던 새 값을 뜻한다.
        jdbc.update("""
                INSERT INTO program_metadata
                    (program_id, version, install_location, installation_status, collected_at, registrations)
                VALUES (?, ?, ?, ?, ?, ?)
                ON CONFLICT (program_id) DO UPDATE SET
                    version = excluded.version, install_location = excluded.install_location,
                    installation_status = excluded.installation_status, collected_at = excluded.collected_at,
                    registrations = excluded.registrations""",
                params(m.programId(), m.version(), m.installLocation(), m.installationStatus(), m.collectedAt(),
                        m.registrations()));
    }
}
