package com.aiagent.application.repository;

import static com.aiagent.core.database.SqlValues.params;

import java.time.Instant;

import com.aiagent.core.model.CollectionStatus;
import com.aiagent.core.model.EndType;
import com.aiagent.core.model.RequestStatus;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** 요청의 생성과 상태 변경. 조회는 core의 RequestRepository를 사용한다. */
@Repository
public class RequestControlRepository {

    private final JdbcTemplate jdbc;

    public RequestControlRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * 새 분석 요청을 만든다. 상태는 COLLECTING으로 시작한다.
     *
     * @param rootPath 사용자가 지정한 분석 시작 경로
     * @param minSizeBytes 분석 대상으로 선별할 최소 용량(바이트). 0이면 용량으로 제외하지 않는다
     * @param settings 한도 등 요청 설정(JSON 문자열)
     * @param startedAt 요청 시작 시각
     * @return 새로 발급된 요청 ID
     */
    public long create(String rootPath, long minSizeBytes, String settings, Instant startedAt) {
        // 요청을 추가하고, 자동 발급된 ID를 바로 돌려받는다(RETURNING). 상태는 COLLECTING, 세대와 재그룹화 횟수는 0으로 시작한다.
        return jdbc.queryForObject("""
                INSERT INTO analysis_request
                    (root_path, min_size_bytes, status, started_at, settings, grouping_revision, regroup_count)
                VALUES (?, ?, 'COLLECTING', ?, ?, 0, 0) RETURNING id""", Long.class,
                params(rootPath, minSizeBytes, startedAt, settings));
    }

    /**
     * 초기 탐색을 시작했다고 기록한다. 탐색은 요청마다 한 번만 시작할 수 있다.
     *
     * @param requestId 분석 요청 ID
     * @return 시작했으면 true. 이미 탐색했거나, 탐색 단계가 아니거나, 취소 요청된 요청이면 false
     */
    public boolean startCollection(long requestId) {
        // 아직 탐색하지 않은 요청만 바꾸므로 두 번 호출해도 한 번만 성공한다.
        return jdbc.update("""
                UPDATE analysis_request SET collection_status = 'RUNNING'
                WHERE id = ? AND collection_status = 'NOT_STARTED' AND status = 'COLLECTING'
                AND cancel_requested_at IS NULL""", requestId) == 1;
    }

    /**
     * 진행 중인 초기 탐색의 결과를 기록한다.
     *
     * @param requestId 분석 요청 ID
     * @param result 탐색을 끝까지 마쳤으면 COMPLETED, 예외로 중단되었으면 FAILED
     */
    public void endCollection(long requestId, CollectionStatus result) {
        jdbc.update("UPDATE analysis_request SET collection_status = ? WHERE id = ? AND collection_status = 'RUNNING'",
                params(result, requestId));
    }

    /**
     * 요청의 진행 상태를 변경한다. 종료되었거나 취소 요청된 요청은 변경할 수 없다. 종료는 {@link #end}로만 처리한다.
     *
     * @param requestId 분석 요청 ID
     * @param status 새 진행 상태. ENDED는 허용하지 않는다
     * @return 변경했으면 true
     */
    public boolean updateStatus(long requestId, RequestStatus status) {
        if (status == RequestStatus.ENDED) {
            throw new IllegalArgumentException("종료는 종료 처리의 종류와 함께 기록해야 합니다.");
        }
        // 종료되지 않았고 취소 요청도 없는 요청만 상태를 바꾼다. 조건에 맞지 않으면 0건이 바뀐다.
        return jdbc.update("""
                UPDATE analysis_request SET status = ?
                WHERE id = ? AND status <> 'ENDED' AND cancel_requested_at IS NULL""",
                params(status, requestId)) == 1;
    }

    /**
     * 요청을 실제로 종료한다. 상태를 ENDED로 바꾸고, 완료·취소·실패 중 어느 처리가 종료했는지 end_type에 기록한다.
     * 취소 신호만 남기는 {@link #requestCancel}과 달리 완료와 실패에도 사용하며, 이후에는 진행 상태를 바꿀 수 없다.
     *
     * <p>여러 종료 처리가 겹치면 먼저 기록한 쪽이 맡는다. true를 받은 처리만 확정이나 정리를 계속할 수 있다.
     *
     * <ul>
     * <li>COMPLETE: 진행 중이고 취소 요청이 없을 때만 가능하다.
     * <li>CANCEL: 진행 중이거나, 정리에 실패한 취소를 다시 처리할 때 가능하다.
     * <li>FAIL: 진행 중이거나, 확정하지 못하고 남은 COMPLETE를 넘겨받거나, 정리에 실패한 FAIL을 다시 처리할 때 가능하다.
     * </ul>
     *
     * @param requestId 분석 요청 ID
     * @param type      종료 처리의 종류
     * @return 이 처리가 요청의 종료를 맡았으면 true. 다른 종료 처리가 이미 맡았으면 false
     */
    public boolean end(long requestId, EndType type) {
        // 종료 상태로 바꾸되, 종료 종류(?1)마다 허용 조건이 다르다. CASE는 switch문처럼 ?1에 맞는 조건 하나를 고른다.
        // - COMPLETE(완료): 아직 종료되지 않았고 취소 요청도 없을 때
        // - CANCEL(취소): 아직 종료되지 않았거나, 이미 취소로 종료되었을 때
        // - 그 외(실패): 아직 종료되지 않았거나, 취소가 아닌 종류로 종료되었을 때
        // 고른 조건이 거짓이면 0건이 바뀐다.
        // IS NOT은 "다르다"는 뜻이다. <>와 달리 end_type이 NULL이어도 비교할 수 있다.
        return jdbc.update("""
                UPDATE analysis_request SET status = 'ENDED', end_type = ?1
                WHERE id = ?2 AND CASE ?1
                    WHEN 'COMPLETE' THEN status <> 'ENDED' AND cancel_requested_at IS NULL
                    WHEN 'CANCEL' THEN status <> 'ENDED' OR end_type = 'CANCEL'
                    ELSE status <> 'ENDED' OR end_type IS NOT 'CANCEL' END""",
                params(type, requestId)) == 1;
    }

    /**
     * 사용자가 취소를 요청했다는 신호로 취소 시각을 기록한다. 최초 시각만 유지한다.
     * 요청을 종료하지는 않으므로 상태는 그대로이며, 실제 종료는 {@link #end}에 CANCEL을 전달해 처리한다.
     *
     * <p>실행 중인 분석이 멈추기 전에도 결과가 더 쌓이지 않도록, 커밋된 이후의 신규 제출과 진행 상태 변경, 완료 처리는 차단된다.
     *
     * @param requestId 분석 요청 ID
     * @param requestedAt 사용자가 취소를 요청한 시각
     * @return 이번 호출로 기록했으면 true. 이미 취소 요청되었거나 종료된 요청이면 false
     */
    public boolean requestCancel(long requestId, Instant requestedAt) {
        // 아직 취소 요청이 없고 종료되지 않은 요청에만 취소 시각을 기록한다. 그래서 최초 시각이 유지된다.
        return jdbc.update("""
                UPDATE analysis_request SET cancel_requested_at = ?
                WHERE id = ? AND cancel_requested_at IS NULL AND status <> 'ENDED'""",
                params(requestedAt, requestId)) == 1;
    }

    /**
     * 그룹 재검토를 위해 그룹화 세대와 반복 횟수를 1씩 증가시킨다.
     *
     * @param requestId 분석 요청 ID
     * @return 증가시켰으면 true. 종료되었거나 취소 요청된 요청이면 false
     */
    public boolean startNextGroupingRevision(long requestId) {
        // 진행 중인 요청의 그룹화 세대와 재그룹화 횟수를 1씩 늘린다.
        return jdbc.update("""
                UPDATE analysis_request
                SET grouping_revision = grouping_revision + 1, regroup_count = regroup_count + 1
                WHERE id = ? AND status <> 'ENDED' AND cancel_requested_at IS NULL""", requestId) == 1;
    }

    /**
     * 요청 상태를 확인하고 작업하는 사이에 다른 연결이 데이터를 바꾸지 못하도록 쓰기 잠금을 먼저 얻는다(비관적 락).
     * SQLite에는 SELECT FOR UPDATE가 없으므로, 값을 바꾸지 않는 UPDATE를 실행해 잠금만 얻는다.
     *
     * <ul>
     * <li>트랜잭션 안에서 첫 작업으로 호출해야 한다. 트랜잭션 밖에서 호출하면 UPDATE가 끝나는 즉시 잠금이 풀린다.
     * <li>잠금은 이 요청의 행이 아니라 DB 파일 전체에 걸리며, 트랜잭션이 끝날 때 풀린다.
     * <li>그동안 다른 연결의 쓰기는 busy_timeout(기본 5초)까지 기다리고, 넘으면 SQLITE_BUSY로 실패한다.
     * </ul>
     *
     * @param requestId 분석 요청 ID
     * @return 요청이 있으면 true. 이미 정리되어 없으면 false
     */
    public boolean lock(long requestId) {
        // 상태에 같은 값을 다시 넣는다. 값은 바뀌지 않지만 쓰기 작업이므로 쓰기 잠금을 얻는다.
        return jdbc.update("UPDATE analysis_request SET status = status WHERE id = ?", requestId) == 1;
    }
}
