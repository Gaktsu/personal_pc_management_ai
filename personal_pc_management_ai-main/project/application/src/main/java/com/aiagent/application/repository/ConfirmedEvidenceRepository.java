package com.aiagent.application.repository;

import static com.aiagent.core.database.SqlValues.params;

import com.aiagent.core.model.Evidence;
import com.aiagent.core.model.EvidenceValidity;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** 확정 근거의 추가와 유효성 변경. 기존 근거의 내용은 덮어쓰지 않는다. */
@Repository
public class ConfirmedEvidenceRepository {

    private final JdbcTemplate jdbc;

    public ConfirmedEvidenceRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * 확정 근거를 추가한다.
     *
     * @param e 저장할 근거. id는 사용하지 않는다
     * @return 새로 발급된 확정 근거 ID
     */
    public long insert(Evidence e) {
        // 확정 근거를 추가하고, 자동 발급된 ID를 바로 돌려받는다(RETURNING).
        return jdbc.queryForObject("""
                INSERT INTO evidence (type, source, content, source_target_id, source_program_id, content_hash,
                    collected_at, validity_status, source_relationship_id)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?) RETURNING id""", Long.class,
                params(e.type(), e.source(), e.content(), e.sourceTargetId(), e.sourceProgramId(), e.contentHash(),
                        e.collectedAt(), e.validityStatus(), e.sourceRelationshipId()));
    }

    /**
     * 근거의 유효성 상태만 변경한다. 내용은 유지한다.
     *
     * @param evidenceId 확정 근거 ID
     * @param validity 새 유효성 상태
     * @return 변경했으면 true. 없는 근거이면 false
     */
    public boolean updateValidity(long evidenceId, EvidenceValidity validity) {
        // 근거의 유효성 상태만 바꾼다.
        return jdbc.update("UPDATE evidence SET validity_status = ? WHERE id = ?", params(validity, evidenceId)) == 1;
    }

    /**
     * 확정 데이터와 임시 제출 어디에서도 사용하지 않는 근거를 모두 삭제한다. 특정 요청으로 한정하지 않는다.
     *
     * @return 삭제한 근거 수
     */
    public int deleteUnreferenced() {
        // 어디에서도 사용하지 않는 근거를 삭제한다.
        // 1) 괄호 안: 연결 테이블 6개에서 사용 중인 근거 ID를 모아 하나의 목록으로 합친다(UNION).
        // 2) 바깥: 그 목록에 없는(NOT IN) 근거를 삭제한다.
        // 임시 연결 테이블은 evidence_id가 비어 있을 수 있어 NULL을 뺀다. 목록에 NULL이 하나라도 있으면
        // "목록에 없다"를 확신할 수 없다고 판단해 아무것도 삭제되지 않기 때문이다.
        return jdbc.update("""
                DELETE FROM evidence WHERE id NOT IN (
                    SELECT evidence_id FROM analysis_evidence
                    UNION SELECT evidence_id FROM program_target_evidence
                    UNION SELECT evidence_id FROM relationship_evidence
                    UNION SELECT evidence_id FROM temp_analysis_evidence WHERE evidence_id IS NOT NULL
                    UNION SELECT evidence_id FROM temp_group_evidence WHERE evidence_id IS NOT NULL
                    UNION SELECT evidence_id FROM temp_relationship_evidence WHERE evidence_id IS NOT NULL)""");
    }
}
