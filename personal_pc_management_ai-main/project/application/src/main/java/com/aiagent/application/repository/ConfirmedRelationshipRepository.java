package com.aiagent.application.repository;

import static com.aiagent.core.database.SqlValues.params;

import java.util.List;

import com.aiagent.core.model.LinkValidity;
import com.aiagent.core.model.Relationship;
import com.aiagent.core.model.RelationshipMember;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/** 확정 관계와 참여 대상 및 근거 연결의 갱신. */
@Repository
public class ConfirmedRelationshipRepository {

    private final JdbcTemplate jdbc;

    public ConfirmedRelationshipRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * 확정 관계를 저장한다. relationshipKey가 같은 관계가 있으면 ID를 유지하고 내용과 연결을 대체한다.
     *
     * @param r 저장할 관계. id는 사용하지 않는다
     * @param members 참여 대상과 역할. 기존 참여 대상을 모두 대체한다
     * @param evidenceIds 연결할 확정 근거 ID 목록. 기존 연결을 모두 대체한다
     * @return 저장된 관계 ID
     */
    @Transactional
    public long save(Relationship r, List<RelationshipMember> members, List<Long> evidenceIds) {
        // 처음이면 추가하고, 같은 식별 키의 관계가 이미 있으면(ON CONFLICT) 그 행을 수정한다. excluded는 방금 넣으려던 새 값을 뜻한다.
        // RETURNING은 저장된 행의 ID를 돌려준다. 추가했으면 새 ID, 수정했으면 기존 ID이다.
        long relationshipId = jdbc.queryForObject("""
                INSERT INTO relationship (relationship_key, relationship_type, reasoning, validity_status)
                VALUES (?, ?, ?, ?)
                ON CONFLICT (relationship_key) DO UPDATE SET
                    relationship_type = excluded.relationship_type, reasoning = excluded.reasoning,
                    validity_status = excluded.validity_status
                RETURNING id""", Long.class,
                params(r.relationshipKey(), r.relationshipType(), r.reasoning(), r.validityStatus()));
        deleteLinks(relationshipId);
        for (RelationshipMember member : members) {
            // 관계에 참여한 대상과 역할을 한 건씩 추가한다.
            jdbc.update("INSERT INTO relationship_target (relationship_id, target_id, role) VALUES (?, ?, ?)",
                    relationshipId, member.targetId(), member.role());
        }
        for (long evidenceId : evidenceIds) {
            // 관계의 근거 연결을 한 건씩 추가한다.
            jdbc.update("INSERT INTO relationship_evidence (relationship_id, evidence_id) VALUES (?, ?)",
                    relationshipId, evidenceId);
        }
        return relationshipId;
    }

    /**
     * 관계의 유효성 상태만 변경한다.
     *
     * @param relationshipId 확정 관계 ID
     * @param validity 새 유효성 상태
     * @return 변경했으면 true. 없는 관계이면 false
     */
    public boolean updateValidity(long relationshipId, LinkValidity validity) {
        // 관계의 유효성 상태만 바꾼다.
        return jdbc.update("UPDATE relationship SET validity_status = ? WHERE id = ?",
                params(validity, relationshipId)) == 1;
    }

    /**
     * 관계와 그 참여 대상, 근거 연결을 삭제한다. 대상과 근거 자체는 삭제하지 않는다.
     *
     * @param relationshipId 확정 관계 ID
     * @return 삭제했으면 true. 없는 관계이면 false
     */
    @Transactional
    public boolean delete(long relationshipId) {
        deleteLinks(relationshipId);
        // 관계를 삭제한다. 참여 대상이나 근거 연결이 이 행을 참조하고 있으면 DB가 삭제를 막으므로 위에서 먼저 지운다.
        return jdbc.update("DELETE FROM relationship WHERE id = ?", relationshipId) == 1;
    }

    /**
     * 관계의 참여 대상과 근거 연결을 삭제한다.
     *
     * @param relationshipId 확정 관계 ID
     */
    private void deleteLinks(long relationshipId) {
        // 관계의 참여 대상 연결을 모두 삭제한다. 대상 자체는 남는다.
        jdbc.update("DELETE FROM relationship_target WHERE relationship_id = ?", relationshipId);
        // 관계의 근거 연결을 모두 삭제한다. 근거 자체는 남는다.
        jdbc.update("DELETE FROM relationship_evidence WHERE relationship_id = ?", relationshipId);
    }

    /**
     * 어떤 근거의 출처로도 사용되지 않는 관계를 모두 삭제한다. 특정 요청으로 한정하지 않는다.
     *
     * @return 삭제한 관계 수
     */
    @Transactional
    public int deleteUnreferenced() {
        // 어떤 근거의 출처로도 쓰이지 않는 관계를 찾는다.
        // 1) 괄호 안: 확정 근거와 임시 근거에서 출처로 쓰인 관계 ID를 모아 하나의 목록으로 합친다(UNION).
        // 2) 바깥: 그 목록에 없는(NOT IN) 관계의 ID를 가져온다.
        // 목록에 NULL이 있으면 NOT IN이 아무것도 찾지 못하므로 NULL은 뺀다.
        List<Long> unused = jdbc.queryForList("""
                SELECT id FROM relationship WHERE id NOT IN (
                    SELECT source_relationship_id FROM evidence WHERE source_relationship_id IS NOT NULL
                    UNION SELECT source_relationship_id FROM temp_evidence WHERE source_relationship_id IS NOT NULL)""",
                Long.class);
        unused.forEach(this::delete);
        return unused.size();
    }
}
