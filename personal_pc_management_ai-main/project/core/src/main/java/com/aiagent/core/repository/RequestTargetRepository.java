package com.aiagent.core.repository;

import static com.aiagent.core.database.SqlValues.params;
import static com.aiagent.core.database.SqlValues.rowMapper;

import java.util.List;
import java.util.Optional;

import com.aiagent.core.model.RequestScope;
import com.aiagent.core.model.RequestTarget;
import com.aiagent.core.model.TargetAnalysisStatus;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** 요청별 허용 대상과 분석 진행 상태. 여기에 등록된 대상만 요청에서 접근할 수 있다. */
@Repository
public class RequestTargetRepository {

    private final JdbcTemplate jdbc;

    public RequestTargetRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * 대상을 요청의 허용 목록에 추가한다. 분석 상태는 PENDING으로 시작한다.
     * 경로와 보호 정책은 검사하지 않으므로 호출 전에 검사를 마쳐야 한다.
     *
     * @param requestId 분석 요청 ID
     * @param targetId 대상 ID
     * @param scope 허용된 경위(초기 범위 또는 승인된 확장)
     * @throws RequestAccessException 없는 대상이거나 다른 요청의 임시 대상인 경우
     */
    public void add(long requestId, long targetId, RequestScope scope) {
        // VALUES 대신 SELECT의 결과를 넣는다(INSERT ... SELECT). 조건에 맞는 대상이 조회될 때만 추가하기 위해서이다.
        // 조건: 대상(?2)이 확정되었거나(CONFIRMED), 이 요청(?1)이 직접 등록한 대상일 것
        // 조건에 맞지 않으면 SELECT 결과가 없어 아무것도 추가되지 않는다(0건).
        int added = jdbc.update("""
                INSERT INTO request_target (request_id, target_id, scope_type, analysis_status, reanalysis_required)
                SELECT ?1, t.id, ?3, 'PENDING', 0 FROM target t
                WHERE t.id = ?2 AND (t.registration_status = 'CONFIRMED' OR t.created_request_id = ?1)""",
                params(requestId, targetId, scope));
        if (added == 0) {
            throw new RequestAccessException("요청에 추가할 수 없는 대상입니다: " + targetId);
        }
    }

    /**
     * 요청에 허용된 대상 한 건과 분석 상태를 조회한다.
     *
     * @param requestId 분석 요청 ID
     * @param targetId 대상 ID
     * @return 허용 정보. 허용되지 않은 대상이면 빈 값
     */
    public Optional<RequestTarget> find(long requestId, long targetId) {
        // 요청의 허용 목록에서 대상 한 건을 가져온다.
        return jdbc.query("SELECT * FROM request_target WHERE request_id = ? AND target_id = ?",
                rowMapper(RequestTarget.class), requestId, targetId).stream().findFirst();
    }

    /**
     * 요청에 허용된 대상을 나누어 조회한다.
     *
     * @param requestId 분석 요청 ID
     * @param limit 최대 조회 개수
     * @param offset 앞에서 건너뛸 개수
     * @return 허용 대상 목록(대상 ID 순)
     */
    public List<RequestTarget> findAll(long requestId, int limit, int offset) {
        // 요청의 허용 목록을 대상 ID 순으로 나누어 가져온다. LIMIT은 가져올 개수, OFFSET은 건너뛸 개수이다.
        return jdbc.query("SELECT * FROM request_target WHERE request_id = ? ORDER BY target_id LIMIT ? OFFSET ?",
                rowMapper(RequestTarget.class), requestId, limit, offset);
    }

    /**
     * 대상이 요청에 허용되었는지 검사한다.
     *
     * @param requestId 분석 요청 ID
     * @param targetId 대상 ID
     * @throws RequestAccessException 허용되지 않은 대상인 경우
     */
    public void requireAllowed(long requestId, long targetId) {
        if (find(requestId, targetId).isEmpty()) {
            throw new RequestAccessException("요청에 허용되지 않은 대상입니다: " + targetId);
        }
    }

    /**
     * 대상의 분석 진행 상태를 변경한다.
     *
     * @param requestId 분석 요청 ID
     * @param targetId 대상 ID
     * @param status 새 분석 상태
     * @param failureReason 실패나 누락 이유. 없으면 null
     * @return 변경했으면 true. 허용되지 않은 대상이면 false
     */
    public boolean updateAnalysisStatus(long requestId, long targetId, TargetAnalysisStatus status, String failureReason) {
        // 요청에 허용된 대상의 분석 상태와 실패 이유를 바꾼다. 허용되지 않은 대상이면 0건이 바뀐다.
        return jdbc.update("""
                UPDATE request_target SET analysis_status = ?, failure_reason = ?
                WHERE request_id = ? AND target_id = ?""", params(status, failureReason, requestId, targetId)) == 1;
    }

    /**
     * 대상의 재분석 필요 여부를 변경한다.
     *
     * @param requestId 분석 요청 ID
     * @param targetId 대상 ID
     * @param required 재분석이 필요하면 true
     * @return 변경했으면 true. 허용되지 않은 대상이면 false
     */
    public boolean updateReanalysisRequired(long requestId, long targetId, boolean required) {
        // 요청에 허용된 대상의 재분석 필요 여부를 바꾼다. 허용되지 않은 대상이면 0건이 바뀐다.
        return jdbc.update("UPDATE request_target SET reanalysis_required = ? WHERE request_id = ? AND target_id = ?",
                params(required, requestId, targetId)) == 1;
    }

    /**
     * 분석하거나 다시 검토할 대상을 조회한다. 묶음에 배정되었거나, 재분석이 필요하거나, 분석하지 못한 대상이다.
     *
     * @param requestId 분석 요청 ID
     * @param limit 최대 조회 개수
     * @param offset 앞에서 건너뛸 개수
     * @return 검토 대상 목록(대상 ID 순)
     */
    public List<RequestTarget> findReviewTargets(long requestId, int limit, int offset) {
        // 요청의 허용 목록에는 탐색한 모든 파일이 있으므로, 분석과 관련된 대상만 남긴다.
        return jdbc.query("""
                SELECT rt.* FROM request_target rt
                WHERE rt.request_id = ? AND (rt.reanalysis_required = 1 OR rt.analysis_status <> 'PENDING' OR EXISTS (
                    SELECT 1 FROM analysis_batch_target b
                    WHERE b.request_id = rt.request_id AND b.target_id = rt.target_id))
                ORDER BY rt.target_id LIMIT ? OFFSET ?""", rowMapper(RequestTarget.class), requestId, limit, offset);
    }
}
