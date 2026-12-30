package com.aiagent.application.repository;

import static com.aiagent.core.database.SqlValues.params;

import java.util.List;
import java.util.Set;

import com.aiagent.core.model.LinkValidity;
import com.aiagent.core.model.ProgramTarget;
import com.aiagent.core.model.ProgramTargetRole;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/** 확정 그룹의 갱신. 검토하지 않은 구성원을 보존하도록 구성원 단위로만 변경한다 (설계 5.6). */
@Repository
public class ConfirmedGroupRepository {

    private final JdbcTemplate jdbc;

    public ConfirmedGroupRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * 그룹 구성원 한 건을 저장한다. 이미 있으면 내용, 역할, 근거 연결을 대체한다. 다른 구성원은 변경하지 않는다.
     *
     * @param member 저장할 구성원(프로그램 ID와 대상 ID 포함)
     * @param roles 구성원의 역할. 기존 역할을 모두 대체한다
     * @param evidenceIds 연결할 확정 근거 ID 목록. 기존 연결을 모두 대체한다
     */
    @Transactional
    public void saveMember(ProgramTarget member, Set<ProgramTargetRole> roles, List<Long> evidenceIds) {
        // 처음이면 추가하고, 프로그램 ID와 대상 ID가 모두 같은 행이 이미 있으면(ON CONFLICT) 그 행을 수정한다.
        // excluded는 방금 넣으려던 새 값을 뜻한다.
        jdbc.update("""
                INSERT INTO program_target (program_id, target_id, reasoning, validity_status) VALUES (?, ?, ?, ?)
                ON CONFLICT (program_id, target_id) DO UPDATE SET
                    reasoning = excluded.reasoning, validity_status = excluded.validity_status""",
                params(member.programId(), member.targetId(), member.reasoning(), member.validityStatus()));
        deleteLinks(member.programId(), member.targetId());
        for (ProgramTargetRole role : roles) {
            // 구성원의 역할을 한 건씩 추가한다.
            jdbc.update("INSERT INTO program_target_role (program_id, target_id, relationship_type) VALUES (?, ?, ?)",
                    params(member.programId(), member.targetId(), role));
        }
        for (long evidenceId : evidenceIds) {
            // 구성원의 근거 연결을 한 건씩 추가한다.
            jdbc.update("INSERT INTO program_target_evidence (program_id, target_id, evidence_id) VALUES (?, ?, ?)",
                    member.programId(), member.targetId(), evidenceId);
        }
    }

    /**
     * 그룹 구성원의 유효성 상태만 변경한다.
     *
     * @param programId 프로그램 ID
     * @param targetId 대상 ID
     * @param validity 새 유효성 상태
     * @return 변경했으면 true. 없는 구성원이면 false
     */
    public boolean updateValidity(long programId, long targetId, LinkValidity validity) {
        // 구성원의 유효성 상태만 바꾼다.
        return jdbc.update("UPDATE program_target SET validity_status = ? WHERE program_id = ? AND target_id = ?",
                params(validity, programId, targetId)) == 1;
    }

    /**
     * 그룹 구성원 한 건과 그 역할, 근거 연결을 삭제한다. 대상과 근거 자체는 삭제하지 않는다.
     *
     * @param programId 프로그램 ID
     * @param targetId 대상 ID
     * @return 삭제했으면 true. 없는 구성원이면 false
     */
    @Transactional
    public boolean deleteMember(long programId, long targetId) {
        deleteLinks(programId, targetId);
        // 구성원 연결을 삭제한다. 역할이나 근거 연결이 이 행을 참조하고 있으면 DB가 삭제를 막으므로 위에서 먼저 지운다.
        return jdbc.update("DELETE FROM program_target WHERE program_id = ? AND target_id = ?", programId, targetId) == 1;
    }

    /**
     * 구성원의 역할과 근거 연결을 삭제한다.
     *
     * @param programId 프로그램 ID
     * @param targetId 대상 ID
     */
    private void deleteLinks(long programId, long targetId) {
        // 구성원의 역할을 모두 삭제한다.
        jdbc.update("DELETE FROM program_target_role WHERE program_id = ? AND target_id = ?", programId, targetId);
        // 구성원의 근거 연결을 모두 삭제한다. 근거 자체는 남는다.
        jdbc.update("DELETE FROM program_target_evidence WHERE program_id = ? AND target_id = ?", programId, targetId);
    }
}
