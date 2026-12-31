package com.aiagent.core.repository;

import static com.aiagent.core.database.SqlValues.params;
import static com.aiagent.core.database.SqlValues.rowMapper;

import java.util.List;
import java.util.Optional;

import com.aiagent.core.model.ProgramObservation;
import com.aiagent.core.model.ProgramSourceResult;
import com.aiagent.core.model.TargetObservation;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** 현재 요청에서 관찰한 메타데이터와 설치 정보. 재조회하면 같은 요청의 이전 관찰값을 대체한다. */
@Repository
public class ObservationRepository {

    private final JdbcTemplate jdbc;
    private final ProgramRepository programs;

    public ObservationRepository(JdbcTemplate jdbc, ProgramRepository programs) {
        this.jdbc = jdbc;
        this.programs = programs;
    }

    /**
     * 대상의 관찰값을 저장한다. 같은 요청의 이전 관찰값이 있으면 대체한다.
     *
     * @param o 저장할 관찰값(요청 ID와 대상 ID 포함)
     */
    public void saveTarget(TargetObservation o) {
        // 처음이면 추가하고, 이미 있으면 수정한다.
        // 1) INSERT로 새 행을 넣어 본다.
        // 2) 요청 ID와 대상 ID가 모두 같은 행이 이미 있으면(ON CONFLICT) 오류를 내는 대신 그 행을 수정한다(DO UPDATE SET).
        // excluded는 방금 넣으려던 새 값을 뜻한다. 예: size_bytes = excluded.size_bytes는 기존 용량을 새 용량으로 바꾼다.
        jdbc.update("""
                INSERT INTO temp_target_metadata (request_id, target_id, modified_at, protection_status, collected_at,
                    coverage_status, excluded_protected_count, coverage_hash, metadata_hash, size_bytes,
                    direct_metadata_hash, scan_status, change_status, protected_bytes, contains_guarded, volume_id)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (request_id, target_id) DO UPDATE SET
                    modified_at = excluded.modified_at, protection_status = excluded.protection_status,
                    collected_at = excluded.collected_at, coverage_status = excluded.coverage_status,
                    excluded_protected_count = excluded.excluded_protected_count,
                    coverage_hash = excluded.coverage_hash, metadata_hash = excluded.metadata_hash,
                    size_bytes = excluded.size_bytes, direct_metadata_hash = excluded.direct_metadata_hash,
                    scan_status = excluded.scan_status, change_status = excluded.change_status,
                    protected_bytes = excluded.protected_bytes, contains_guarded = excluded.contains_guarded,
                    volume_id = excluded.volume_id""",
                params(o.requestId(), o.targetId(), o.modifiedAt(), o.protectionStatus(), o.collectedAt(),
                        o.coverageStatus(), o.excludedProtectedCount(), o.coverageHash(), o.metadataHash(),
                        o.sizeBytes(), o.directMetadataHash(), o.scanStatus(), o.changeStatus(), o.protectedBytes(),
                        o.containsGuarded(), o.volumeId()));
    }

    /**
     * 현재 요청에서 관찰한 대상 메타데이터를 조회한다.
     *
     * @param requestId 분석 요청 ID
     * @param targetId 대상 ID
     * @return 관찰값. 없으면 빈 값
     */
    public Optional<TargetObservation> findTarget(long requestId, long targetId) {
        // 요청 ID와 대상 ID가 모두 같은 관찰값을 가져온다.
        return jdbc.query("SELECT * FROM temp_target_metadata WHERE request_id = ? AND target_id = ?",
                rowMapper(TargetObservation.class), requestId, targetId).stream().findFirst();
    }

    /**
     * 프로그램의 설치 관찰값을 저장한다. 같은 요청의 이전 관찰값이 있으면 대체한다.
     *
     * @param o 저장할 설치 관찰값(요청 ID와 프로그램 ID 포함)
     * @throws RequestAccessException 다른 요청의 임시 프로그램이거나 없는 프로그램인 경우
     */
    public void saveProgram(ProgramObservation o) {
        programs.requireVisible(o.requestId(), o.programId());
        // 처음이면 추가하고, 요청 ID와 프로그램 ID가 모두 같은 행이 이미 있으면(ON CONFLICT) 그 행을 수정한다.
        // excluded는 방금 넣으려던 새 값을 뜻한다.
        jdbc.update("""
                INSERT INTO temp_program_observation
                    (request_id, program_id, version, install_location, installation_status, collected_at,
                    registrations, change_status)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (request_id, program_id) DO UPDATE SET
                    version = excluded.version, install_location = excluded.install_location,
                    installation_status = excluded.installation_status, collected_at = excluded.collected_at,
                    registrations = excluded.registrations, change_status = excluded.change_status""",
                params(o.requestId(), o.programId(), o.version(), o.installLocation(), o.installationStatus(),
                        o.collectedAt(), o.registrations(), o.changeStatus()));
    }

    /**
     * 설치 목록 출처 하나의 조회 결과를 저장한다. 같은 요청에서 다시 조회했으면 이전 결과를 대체한다.
     *
     * @param r 저장할 조회 결과(요청 ID와 출처 포함)
     */
    public void saveProgramSource(ProgramSourceResult r) {
        // 처음이면 추가하고, 요청 ID와 출처가 모두 같은 행이 이미 있으면(ON CONFLICT) 그 행을 수정한다.
        jdbc.update("""
                INSERT INTO temp_program_source
                    (request_id, source, scan_status, failure_code, program_count, collected_at)
                VALUES (?, ?, ?, ?, ?, ?)
                ON CONFLICT (request_id, source) DO UPDATE SET
                    scan_status = excluded.scan_status, failure_code = excluded.failure_code,
                    program_count = excluded.program_count, collected_at = excluded.collected_at""",
                params(r.requestId(), r.source(), r.scanStatus(), r.failureCode(), r.programCount(), r.collectedAt()));
    }

    /**
     * 현재 요청에서 설치 목록을 조회한 출처별 결과를 조회한다. 실패한 출처가 있으면 목록이 불완전하다.
     *
     * @param requestId 분석 요청 ID
     * @return 출처별 조회 결과. 설치 목록을 조회하지 않았으면 빈 목록
     */
    public List<ProgramSourceResult> findProgramSources(long requestId) {
        // 이 요청의 출처별 조회 결과를 모두 가져온다.
        return jdbc.query("SELECT * FROM temp_program_source WHERE request_id = ? ORDER BY source",
                rowMapper(ProgramSourceResult.class), requestId);
    }

    /**
     * 현재 요청에서 관찰한 설치 정보를 조회한다.
     *
     * @param requestId 분석 요청 ID
     * @param programId 프로그램 ID
     * @return 설치 관찰값. 없으면 빈 값
     */
    public Optional<ProgramObservation> findProgram(long requestId, long programId) {
        // 요청 ID와 프로그램 ID가 모두 같은 설치 관찰값을 가져온다.
        return jdbc.query("SELECT * FROM temp_program_observation WHERE request_id = ? AND program_id = ?",
                rowMapper(ProgramObservation.class), requestId, programId).stream().findFirst();
    }
}
