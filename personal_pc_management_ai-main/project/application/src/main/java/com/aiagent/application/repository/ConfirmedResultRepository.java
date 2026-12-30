package com.aiagent.application.repository;

import static com.aiagent.core.database.SqlValues.params;

import java.time.Instant;
import java.util.List;

import com.aiagent.core.model.AnalysisResult;
import com.aiagent.core.model.ResultValidity;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/** 대상별 최신 확정 판단과 근거 연결의 갱신. */
@Repository
public class ConfirmedResultRepository {

    private final JdbcTemplate jdbc;

    public ConfirmedResultRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * 대상의 확정 판단을 저장한다. 기존 판단이 있으면 결과 ID를 유지하고 내용과 근거 연결을 대체한다.
     *
     * @param r 저장할 판단. id는 사용하지 않는다
     * @param evidenceIds 연결할 확정 근거 ID 목록. 기존 연결을 모두 대체한다
     * @return 저장된 결과 ID
     */
    @Transactional
    public long save(AnalysisResult r, List<Long> evidenceIds) {
        // 처음이면 추가하고, 같은 대상의 판단이 이미 있으면(ON CONFLICT) 그 행을 수정한다. excluded는 방금 넣으려던 새 값을 뜻한다.
        // RETURNING은 저장된 행의 ID를 돌려준다. 추가했으면 새 ID, 수정했으면 기존 ID이다.
        long resultId = jdbc.queryForObject("""
                INSERT INTO analysis_result (target_id, purpose, decision_status, confirmed_facts, inference,
                    analysis_scope, analyzed_at, analyzed_metadata_hash, analyzed_direct_hash, analyzed_coverage_hash,
                    validity_status, last_validated_metadata_hash, last_validated_direct_hash,
                    last_validated_coverage_hash, last_validated_at, estimated_reclaimable_bytes)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (target_id) DO UPDATE SET
                    purpose = excluded.purpose, decision_status = excluded.decision_status,
                    confirmed_facts = excluded.confirmed_facts, inference = excluded.inference,
                    analysis_scope = excluded.analysis_scope, analyzed_at = excluded.analyzed_at,
                    analyzed_metadata_hash = excluded.analyzed_metadata_hash,
                    analyzed_direct_hash = excluded.analyzed_direct_hash,
                    analyzed_coverage_hash = excluded.analyzed_coverage_hash,
                    validity_status = excluded.validity_status,
                    last_validated_metadata_hash = excluded.last_validated_metadata_hash,
                    last_validated_direct_hash = excluded.last_validated_direct_hash,
                    last_validated_coverage_hash = excluded.last_validated_coverage_hash,
                    last_validated_at = excluded.last_validated_at,
                    estimated_reclaimable_bytes = excluded.estimated_reclaimable_bytes
                RETURNING id""", Long.class,
                params(r.targetId(), r.purpose(), r.decisionStatus(), r.confirmedFacts(), r.inference(),
                        r.analysisScope(), r.analyzedAt(), r.analyzedMetadataHash(), r.analyzedDirectHash(),
                        r.analyzedCoverageHash(), r.validityStatus(), r.lastValidatedMetadataHash(),
                        r.lastValidatedDirectHash(), r.lastValidatedCoverageHash(), r.lastValidatedAt(),
                        r.estimatedReclaimableBytes()));
        // 기존 근거 연결을 모두 지운다. 바로 아래에서 새 근거로 다시 연결한다.
        jdbc.update("DELETE FROM analysis_evidence WHERE analysis_result_id = ?", resultId);
        for (long evidenceId : evidenceIds) {
            // 판단의 근거 연결을 한 건씩 추가한다.
            jdbc.update("INSERT INTO analysis_evidence (analysis_result_id, evidence_id) VALUES (?, ?)",
                    resultId, evidenceId);
        }
        return resultId;
    }

    /**
     * 판단 내용은 유지하고 유효성 상태만 변경한다.
     *
     * @param targetId 대상 ID
     * @param validity 새 유효성 상태
     * @return 변경했으면 true. 판단이 없으면 false
     */
    public boolean updateValidity(long targetId, ResultValidity validity) {
        // 판단의 유효성 상태만 바꾼다.
        return jdbc.update("UPDATE analysis_result SET validity_status = ? WHERE target_id = ?",
                params(validity, targetId)) == 1;
    }

    /**
     * 재분석 없이 기존 판단이 유효함을 확인했을 때, 마지막 검토 정보만 갱신하고 VALID로 바꾼다.
     * analyzed_* 값은 유지한다 (설계 5.5).
     *
     * @param targetId 대상 ID
     * @param metadataHash 현재 전체 하위 메타데이터 지문
     * @param directHash 현재 직속 항목 지문
     * @param coverageHash 현재 관찰 범위 지문
     * @param validatedAt 유효함을 확인한 시각
     * @param estimatedReclaimableBytes 현재 값으로 다시 계산한 예상 확보 용량(바이트). 미확인이면 null
     * @return 변경했으면 true. 판단이 없으면 false
     */
    public boolean markRevalidated(long targetId, String metadataHash, String directHash, String coverageHash,
            Instant validatedAt, Long estimatedReclaimableBytes) {
        // 유효 상태로 바꾸고 마지막 검토 지문, 검토 시각, 예상 확보 용량만 갱신한다. 분석 당시 값(analyzed_*)은 건드리지 않는다.
        return jdbc.update("""
                UPDATE analysis_result SET validity_status = 'VALID', last_validated_metadata_hash = ?,
                    last_validated_direct_hash = ?, last_validated_coverage_hash = ?, last_validated_at = ?,
                    estimated_reclaimable_bytes = ?
                WHERE target_id = ?""",
                params(metadataHash, directHash, coverageHash, validatedAt, estimatedReclaimableBytes, targetId)) == 1;
    }

    /**
     * 대상의 확정 판단과 근거 연결을 삭제한다. 대상과 근거 자체는 삭제하지 않는다.
     *
     * @param targetId 대상 ID
     * @return 삭제했으면 true. 판단이 없으면 false
     */
    @Transactional
    public boolean delete(long targetId) {
        // 근거 연결에는 대상 ID가 없고 판단 ID만 있다. 그래서 괄호 안에서 대상의 판단 ID를 먼저 찾고, 그 ID의 연결을 삭제한다.
        jdbc.update("""
                DELETE FROM analysis_evidence
                WHERE analysis_result_id IN (SELECT id FROM analysis_result WHERE target_id = ?)""", targetId);
        // 판단을 삭제한다.
        return jdbc.update("DELETE FROM analysis_result WHERE target_id = ?", targetId) == 1;
    }
}
