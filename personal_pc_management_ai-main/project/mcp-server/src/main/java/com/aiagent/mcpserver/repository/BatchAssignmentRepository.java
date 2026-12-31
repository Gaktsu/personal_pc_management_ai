package com.aiagent.mcpserver.repository;

import java.util.List;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** 분석 묶음의 대상 배정. 묶음을 만들거나 상태를 바꾸는 것은 application만 할 수 있다. */
@Repository
public class BatchAssignmentRepository {

    private final JdbcTemplate jdbc;

    public BatchAssignmentRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * 대상이 배정된 묶음을 조회한다.
     *
     * @param requestId 분석 요청 ID
     * @param targetId 대상 ID
     * @return 묶음 ID 목록. 재분석하는 대상은 여러 묶음에 배정될 수 있다
     */
    public List<Long> findBatchIds(long requestId, long targetId) {
        // 대상이 배정된 모든 묶음의 ID를 가져온다.
        return jdbc.queryForList("SELECT batch_id FROM analysis_batch_target WHERE request_id = ? AND target_id = ?",
                Long.class, requestId, targetId);
    }

    /**
     * 추가로 발견한 대상을 묶음에 배정한다. 조건과 예산은 호출하기 전에 검사해야 한다.
     *
     * @param requestId 분석 요청 ID
     * @param batchId 실행 중인 묶음 ID
     * @param targetId 이번 요청에 승인된 대상 ID
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void assign(long requestId, long batchId, long targetId) {
        // 묶음에 대상을 추가한다. 요청에 허용되지 않은 대상은 복합 FK가 차단한다.
        jdbc.update("INSERT INTO analysis_batch_target (request_id, batch_id, target_id) VALUES (?, ?, ?)",
                requestId, batchId, targetId);
    }

    /**
     * 묶음에 추가로 배정한, 초기 범위 밖의 대상 수를 센다.
     *
     * @param requestId 분석 요청 ID
     * @param batchId 묶음 ID
     */
    public int countExpansions(long requestId, long batchId) {
        // 묶음의 대상 중 범위 확장으로 승인된 것만 센다.
        return jdbc.queryForObject("""
                SELECT count(*) FROM analysis_batch_target b
                JOIN request_target rt ON rt.request_id = b.request_id AND rt.target_id = b.target_id
                WHERE b.request_id = ? AND b.batch_id = ? AND rt.scope_type = 'APPROVED_EXPANSION'""",
                Integer.class, requestId, batchId);
    }

    /**
     * 아직 끝나지 않은 묶음 분석에서 결과를 제출하지 않은 대상 수를 센다. 이 대상들의 제출 한도를 남겨 두어야 한다.
     *
     * @param requestId 분석 요청 ID
     * @param batchId 이 묶음만 셀 때의 묶음 ID. null이면 대기 중인 묶음까지 모두 센다
     */
    public int countUnfinished(long requestId, Long batchId) {
        // 대기 중이거나 실행 중인 묶음 분석의 대상 중 완료되지 않은 것을 센다.
        return jdbc.queryForObject("""
                SELECT count(*) FROM analysis_batch_target b
                JOIN analysis_batch a ON a.id = b.batch_id
                JOIN request_target rt ON rt.request_id = b.request_id AND rt.target_id = b.target_id
                WHERE b.request_id = ?1 AND (?2 IS NULL OR b.batch_id = ?2) AND a.stage = 'BATCH_ANALYSIS'
                AND a.status IN ('PENDING', 'RUNNING') AND rt.analysis_status <> 'COMPLETED'""",
                Integer.class, requestId, batchId);
    }

    /**
     * 상위 디렉토리가 이미 분석 대상인지 확인한다. 그렇다면 하위는 상위의 판단에 포함된다.
     *
     * @param requestId 분석 요청 ID
     * @param absolutePath 확인할 대상의 절대 경로
     */
    public boolean isAncestorAssigned(long requestId, String absolutePath) {
        // 묶음에 배정된 대상 중 경로가 "상위 경로\"로 시작하는 것이 있는지 확인한다.
        return jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM analysis_batch_target b JOIN target t ON t.id = b.target_id
                    WHERE b.request_id = ?1 AND substr(?2, 1, length(t.absolute_path) + 1) = t.absolute_path || '\\')""",
                Boolean.class, requestId, absolutePath);
    }
}
