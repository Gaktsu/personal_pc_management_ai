package com.aiagent.application.repository;

import java.util.List;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/** 종료된 요청의 임시 데이터 정리. 확정 데이터는 삭제하지 않는다. */
@Repository
public class RequestCleanupRepository {

    /** 설계 5.9의 명시 삭제 순서. CASCADE 순서에 의존하지 않도록 자식부터 삭제한다. */
    private static final List<String> TABLES_IN_DELETE_ORDER = List.of(
            "temp_grouping_report_group", "temp_grouping_report_target", "temp_grouping_report",
            "temp_analysis_evidence", "temp_group_evidence", "temp_relationship_evidence",
            "temp_analysis_result", "temp_group_target_role", "temp_group_target", "temp_group",
            "temp_evidence", "temp_relationship_target", "temp_relationship",
            "temp_program_observation", "temp_program_source", "temp_target_metadata", "analysis_batch_target",
            "request_target", "analysis_batch", "submission_receipt", "request_budget");

    private final JdbcTemplate jdbc;

    public RequestCleanupRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * 요청의 임시 데이터, 승격되지 않은 식별자, 요청을 한 트랜잭션에서 삭제한다. 진행 중인 트랜잭션이 있으면 참여한다.
     * 요청이 종료되었는지는 검사하지 않으므로 호출 전에 확인해야 한다.
     *
     * @param requestId 정리할 요청 ID
     */
    @Transactional
    public void deleteRequest(long requestId) {
        deleteTemporaryData(requestId);
        deleteRequestRow(requestId);
    }

    /**
     * 요청의 임시 데이터와 승격되지 않은 식별자를 삭제한다. 요청 행은 남긴다.
     * 확정 과정에서 RETIRING 대상 정리를 요청 삭제보다 먼저 수행할 수 있도록 분리했다 (설계 5.9).
     *
     * @param requestId 정리할 요청 ID
     */
    @Transactional
    public void deleteTemporaryData(long requestId) {
        for (String table : TABLES_IN_DELETE_ORDER) {
            // 테이블마다 이 요청의 행을 모두 삭제한다.
            jdbc.update("DELETE FROM " + table + " WHERE request_id = ?", requestId);
        }
        // 이 요청이 등록했지만 확정되지 않은 대상을 삭제한다. 확정된 대상은 소유 요청이 비어 있어 삭제되지 않는다.
        jdbc.update("DELETE FROM target WHERE created_request_id = ? AND registration_status = 'PROVISIONAL'", requestId);
        // 이 요청이 등록했지만 확정되지 않은 프로그램을 삭제한다.
        jdbc.update("DELETE FROM program WHERE created_request_id = ? AND registration_status = 'PROVISIONAL'", requestId);
    }

    /**
     * 요청 행을 삭제한다. 임시 데이터와 미승격 식별자를 먼저 삭제해야 한다.
     *
     * @param requestId 삭제할 요청 ID
     */
    public void deleteRequestRow(long requestId) {
        // 요청 행을 삭제한다.
        jdbc.update("DELETE FROM analysis_request WHERE id = ?", requestId);
    }
}
