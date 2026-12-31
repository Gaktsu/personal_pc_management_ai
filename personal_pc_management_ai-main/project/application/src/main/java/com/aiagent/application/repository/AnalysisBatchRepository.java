package com.aiagent.application.repository;

import static com.aiagent.core.database.SqlValues.params;
import static com.aiagent.core.database.SqlValues.rowMapper;

import java.time.Instant;
import java.util.List;

import com.aiagent.core.model.AnalysisBatch;
import com.aiagent.core.model.BatchStage;
import com.aiagent.core.model.BatchStatus;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/** 분석 묶음과 그룹화/재분석 세션의 배정 및 실행 상태. */
@Repository
public class AnalysisBatchRepository {

    private final JdbcTemplate jdbc;

    public AnalysisBatchRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * 분석 묶음을 만들고 대상을 배정한다. 하나라도 배정할 수 없으면 묶음 생성도 취소된다.
     * 요청에 허용되지 않은 대상은 복합 FK가 차단한다.
     *
     * @param requestId 분석 요청 ID
     * @param stage 묶음 분석, 그룹화, 재분석 중 어느 단계인지
     * @param batchOrder 같은 단계 안에서의 순서(0 이상, 중복 불가)
     * @param targetIds 배정할 대상 ID 목록
     * @return 새로 발급된 묶음 ID
     */
    @Transactional
    public long create(long requestId, BatchStage stage, int batchOrder, List<Long> targetIds) {
        // 대기 상태의 묶음을 추가하고, 자동 발급된 ID를 바로 돌려받는다(RETURNING).
        long batchId = jdbc.queryForObject("""
                INSERT INTO analysis_batch (request_id, stage, batch_order, status)
                VALUES (?, ?, ?, 'PENDING') RETURNING id""", Long.class, params(requestId, stage, batchOrder));
        for (long targetId : targetIds) {
            // 묶음에 대상을 한 건씩 배정한다.
            jdbc.update("INSERT INTO analysis_batch_target (request_id, batch_id, target_id) VALUES (?, ?, ?)",
                    requestId, batchId, targetId);
        }
        return batchId;
    }

    /**
     * 대기 중인 묶음을 실행 상태로 바꾼다.
     *
     * @param requestId 분석 요청 ID
     * @param batchId 묶음 ID
     * @param startedAt 시작 시각
     * @return 변경했으면 true. 대기 상태가 아니면 false
     */
    public boolean start(long requestId, long batchId, Instant startedAt) {
        // 대기 중인 묶음만 실행 상태로 바꾸고 시작 시각을 기록한다. 대기 상태가 아니면 0건이 바뀐다.
        return jdbc.update("""
                UPDATE analysis_batch SET status = 'RUNNING', started_at = ?
                WHERE request_id = ? AND id = ? AND status = 'PENDING'""",
                params(startedAt, requestId, batchId)) == 1;
    }

    /**
     * 대기 또는 실행 중인 묶음을 종료한다.
     *
     * @param requestId 분석 요청 ID
     * @param batchId 묶음 ID
     * @param status 종료 상태(성공, 실패, 중단). 종료 상태인지는 검사하지 않는다
     * @param endedAt 종료 시각
     * @param failureReason 실패 이유. 없으면 null
     * @return 변경했으면 true. 이미 종료된 묶음이면 false
     */
    public boolean finish(long requestId, long batchId, BatchStatus status, Instant endedAt, String failureReason) {
        // 아직 끝나지 않은(대기, 실행) 묶음만 종료 상태로 바꾸고 종료 시각과 실패 이유를 기록한다.
        return jdbc.update("""
                UPDATE analysis_batch SET status = ?, ended_at = ?, failure_reason = ?
                WHERE request_id = ? AND id = ? AND status IN ('PENDING', 'RUNNING')""",
                params(status, endedAt, failureReason, requestId, batchId)) == 1;
    }

    /**
     * 요청의 모든 묶음을 조회한다.
     *
     * @param requestId 분석 요청 ID
     * @return 묶음 목록(ID 순)
     */
    public List<AnalysisBatch> findAll(long requestId) {
        // 요청의 묶음을 모두 가져온다.
        return jdbc.query("SELECT * FROM analysis_batch WHERE request_id = ? ORDER BY id",
                rowMapper(AnalysisBatch.class), requestId);
    }

    /**
     * 묶음에 배정된 대상을 조회한다.
     *
     * @param requestId 분석 요청 ID
     * @param batchId 묶음 ID
     * @return 대상 ID 목록. 보호 대상을 뺀 용량이 큰 순서이며 용량을 모르는 대상은 마지막에 둔다
     */
    public List<Long> findTargetIds(long requestId, long batchId) {
        // 묶음에 배정된 대상(bt)에 관찰값(m)을 붙여 용량이 큰 순서로 가져온다. LEFT JOIN이므로 관찰값이 없는 대상도 나온다.
        return jdbc.queryForList("""
                SELECT bt.target_id FROM analysis_batch_target bt
                LEFT JOIN temp_target_metadata m ON m.request_id = bt.request_id AND m.target_id = bt.target_id
                WHERE bt.request_id = ? AND bt.batch_id = ?
                ORDER BY m.size_bytes - m.protected_bytes DESC NULLS LAST, bt.target_id""", Long.class, requestId, batchId);
    }
}
