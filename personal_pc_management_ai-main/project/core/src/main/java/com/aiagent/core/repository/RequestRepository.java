package com.aiagent.core.repository;

import static com.aiagent.core.database.SqlValues.rowMapper;

import java.util.Optional;

import com.aiagent.core.model.AnalysisRequest;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** 요청 설정과 상태 조회. 변경은 application의 RequestControlRepository만 수행한다. */
@Repository
public class RequestRepository {

    private final JdbcTemplate jdbc;

    public RequestRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * 요청의 설정과 상태를 조회한다.
     *
     * @param requestId 분석 요청 ID
     * @return 요청 정보. 없으면 빈 값
     */
    public Optional<AnalysisRequest> findById(long requestId) {
        // 요청 ID로 요청 한 건을 가져온다.
        return jdbc.query("SELECT * FROM analysis_request WHERE id = ?", rowMapper(AnalysisRequest.class), requestId)
                .stream().findFirst();
    }

    /**
     * 요청에 취소가 기록되었는지 확인한다.
     *
     * @param requestId 분석 요청 ID
     * @return 취소 요청되었으면 true. 요청이 없으면 false
     */
    public boolean isCancelRequested(long requestId) {
        // EXISTS는 괄호 안의 조회 결과가 한 건이라도 있으면 1(true), 없으면 0(false)을 돌려준다.
        // 여기서는 "취소 시각이 기록된 이 요청이 있는가?"를 묻는다. 있는지만 확인하므로 SELECT 1은 아무 의미 없는 값이다.
        return jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM analysis_request WHERE id = ? AND cancel_requested_at IS NOT NULL)",
                Boolean.class, requestId);
    }
}
