package com.aiagent.application.repository;

import static com.aiagent.core.database.SqlValues.params;

import com.aiagent.core.model.ReportValidationStatus;
import com.aiagent.core.model.ResultReviewStatus;
import com.aiagent.core.model.SubmissionReviewStatus;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** application이 임시 제출을 검증한 결과를 기록한다. 제출 내용 자체는 변경하지 않는다. */
@Repository
public class SubmissionReviewRepository {

    private final JdbcTemplate jdbc;

    public SubmissionReviewRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * 임시 분석 결과의 검토 상태를 변경한다.
     *
     * @param requestId 분석 요청 ID
     * @param resultId 임시 결과 ID
     * @param status 새 검토 상태
     * @return 변경했으면 true. 없거나 다른 요청의 결과이면 false
     */
    public boolean updateResult(long requestId, long resultId, ResultReviewStatus status) {
        // 해당 요청의 임시 결과일 때만 검토 상태를 바꾼다.
        return jdbc.update("UPDATE temp_analysis_result SET review_status = ? WHERE request_id = ? AND id = ?",
                params(status, requestId, resultId)) == 1;
    }

    /**
     * 임시 관계의 검토 상태를 변경한다.
     *
     * @param requestId 분석 요청 ID
     * @param relationshipId 임시 관계 ID
     * @param status 새 검토 상태
     * @return 변경했으면 true. 없거나 다른 요청의 관계이면 false
     */
    public boolean updateRelationship(long requestId, long relationshipId, SubmissionReviewStatus status) {
        // 해당 요청의 임시 관계일 때만 검토 상태를 바꾼다.
        return jdbc.update("UPDATE temp_relationship SET review_status = ? WHERE request_id = ? AND id = ?",
                params(status, requestId, relationshipId)) == 1;
    }

    /**
     * 임시 그룹의 검토 상태를 변경한다.
     *
     * @param requestId 분석 요청 ID
     * @param groupId 임시 그룹 ID
     * @param status 새 검토 상태
     * @return 변경했으면 true. 없거나 다른 요청의 그룹이면 false
     */
    public boolean updateGroup(long requestId, long groupId, SubmissionReviewStatus status) {
        // 해당 요청의 임시 그룹일 때만 검토 상태를 바꾼다.
        return jdbc.update("UPDATE temp_group SET review_status = ? WHERE request_id = ? AND id = ?",
                params(status, requestId, groupId)) == 1;
    }

    /**
     * 그룹화 완료 보고의 검증 상태를 변경한다.
     *
     * @param requestId 분석 요청 ID
     * @param reportId 완료 보고 ID
     * @param status 새 검증 상태
     * @return 변경했으면 true. 없거나 다른 요청의 보고이면 false
     */
    public boolean updateReport(long requestId, long reportId, ReportValidationStatus status) {
        // 해당 요청의 완료 보고일 때만 검증 상태를 바꾼다.
        return jdbc.update("UPDATE temp_grouping_report SET validation_status = ? WHERE request_id = ? AND id = ?",
                params(status, requestId, reportId)) == 1;
    }
}
