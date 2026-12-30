package com.aiagent.core.repository;

import static com.aiagent.core.database.SqlValues.rowMapper;

import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

import com.aiagent.core.model.EvidenceRef;
import com.aiagent.core.model.GroupingReportTarget;
import com.aiagent.core.model.ProgramTargetRole;
import com.aiagent.core.model.RelationshipMember;
import com.aiagent.core.model.TempAnalysisResult;
import com.aiagent.core.model.TempGroup;
import com.aiagent.core.model.TempGroupMember;
import com.aiagent.core.model.TempGroupingReport;
import com.aiagent.core.model.TempRelationship;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** 현재 요청의 임시 제출 조회. 제출은 mcp-server, 검토 상태 변경은 application이 담당한다. */
@Repository
public class TempSubmissionQueryRepository {

    private final JdbcTemplate jdbc;

    public TempSubmissionQueryRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * 대상에 대해 제출된 임시 분석 결과를 조회한다.
     *
     * @param requestId 분석 요청 ID
     * @param targetId 대상 ID
     * @return 임시 결과. 없으면 빈 값
     */
    public Optional<TempAnalysisResult> findResultByTarget(long requestId, long targetId) {
        // 해당 요청에서 대상에 제출된 임시 결과를 가져온다. 대상마다 최대 한 건이다.
        return jdbc.query("SELECT * FROM temp_analysis_result WHERE request_id = ? AND target_id = ?",
                rowMapper(TempAnalysisResult.class), requestId, targetId).stream().findFirst();
    }

    /**
     * 요청의 임시 분석 결과를 나누어 조회한다.
     *
     * @param requestId 분석 요청 ID
     * @param limit 최대 조회 개수
     * @param offset 앞에서 건너뛸 개수
     * @return 임시 결과 목록(ID 순)
     */
    public List<TempAnalysisResult> findResults(long requestId, int limit, int offset) {
        // 해당 요청의 임시 결과를 ID 순으로 나누어 가져온다.
        return jdbc.query("SELECT * FROM temp_analysis_result WHERE request_id = ? ORDER BY id LIMIT ? OFFSET ?",
                rowMapper(TempAnalysisResult.class), requestId, limit, offset);
    }

    /**
     * 임시 분석 결과가 참조하는 근거를 조회한다.
     *
     * @param requestId 분석 요청 ID
     * @param resultId 임시 결과 ID
     * @return 근거 참조 목록
     */
    public List<EvidenceRef> findResultEvidence(long requestId, long resultId) {
        // 임시 결과에 연결된 근거 ID를 가져온다. 행마다 확정 근거와 임시 근거 중 하나만 값이 있다.
        return jdbc.query("""
                SELECT evidence_id, temp_evidence_id FROM temp_analysis_evidence
                WHERE request_id = ? AND temp_analysis_result_id = ? ORDER BY id""",
                rowMapper(EvidenceRef.class), requestId, resultId);
    }

    /**
     * 요청의 임시 관계를 나누어 조회한다.
     *
     * @param requestId 분석 요청 ID
     * @param limit 최대 조회 개수
     * @param offset 앞에서 건너뛸 개수
     * @return 임시 관계 목록(ID 순)
     */
    public List<TempRelationship> findRelationships(long requestId, int limit, int offset) {
        // 해당 요청의 임시 관계를 ID 순으로 나누어 가져온다.
        return jdbc.query("SELECT * FROM temp_relationship WHERE request_id = ? ORDER BY id LIMIT ? OFFSET ?",
                rowMapper(TempRelationship.class), requestId, limit, offset);
    }

    /**
     * 임시 관계에 참여한 대상과 역할을 조회한다.
     *
     * @param requestId 분석 요청 ID
     * @param relationshipId 임시 관계 ID
     * @return 참여 대상 목록
     */
    public List<RelationshipMember> findRelationshipMembers(long requestId, long relationshipId) {
        // 임시 관계에 참여한 대상과 역할을 가져온다.
        return jdbc.query("""
                SELECT target_id, role FROM temp_relationship_target
                WHERE request_id = ? AND relationship_id = ? ORDER BY target_id, role""",
                rowMapper(RelationshipMember.class), requestId, relationshipId);
    }

    /**
     * 임시 관계가 참조하는 근거를 조회한다.
     *
     * @param requestId 분석 요청 ID
     * @param relationshipId 임시 관계 ID
     * @return 근거 참조 목록
     */
    public List<EvidenceRef> findRelationshipEvidence(long requestId, long relationshipId) {
        // 임시 관계에 연결된 근거 ID를 가져온다. 행마다 확정 근거와 임시 근거 중 하나만 값이 있다.
        return jdbc.query("""
                SELECT evidence_id, temp_evidence_id FROM temp_relationship_evidence
                WHERE request_id = ? AND relationship_id = ? ORDER BY id""",
                rowMapper(EvidenceRef.class), requestId, relationshipId);
    }

    /**
     * 요청의 임시 그룹을 나누어 조회한다.
     *
     * @param requestId 분석 요청 ID
     * @param limit 최대 조회 개수
     * @param offset 앞에서 건너뛸 개수
     * @return 임시 그룹 목록(ID 순)
     */
    public List<TempGroup> findGroups(long requestId, int limit, int offset) {
        // 해당 요청의 임시 그룹을 ID 순으로 나누어 가져온다.
        return jdbc.query("SELECT * FROM temp_group WHERE request_id = ? ORDER BY id LIMIT ? OFFSET ?",
                rowMapper(TempGroup.class), requestId, limit, offset);
    }

    /**
     * 임시 그룹의 구성원과 각 구성원의 역할을 조회한다.
     *
     * @param requestId 분석 요청 ID
     * @param groupId 임시 그룹 ID
     * @return 구성원 목록. 역할이 없는 구성원은 빈 Set을 가진다
     */
    public List<TempGroupMember> findGroupMembers(long requestId, long groupId) {
        // 구성원(m)에 역할(r)을 붙인다. 역할이 2개인 대상은 2행이 되므로 대상마다 한 행으로 합친다.
        // - LEFT JOIN: 역할이 없는 구성원도 빠지지 않게 한다. 그때 roles는 NULL이다.
        // - GROUP BY: 같은 대상의 여러 행을 한 행으로 묶는다.
        // - group_concat: 묶인 행의 역할을 쉼표로 이어 붙인다. 예: CACHE 행과 SHARED 행 → "CACHE,SHARED"
        return jdbc.query("""
                SELECT m.target_id, m.reanalysis_required, group_concat(r.relationship_type) AS roles
                FROM temp_group_target m LEFT JOIN temp_group_target_role r
                    ON r.request_id = m.request_id AND r.temp_group_id = m.temp_group_id AND r.target_id = m.target_id
                WHERE m.request_id = ? AND m.temp_group_id = ?
                GROUP BY m.target_id, m.reanalysis_required ORDER BY m.target_id""",
                (rs, rowNum) -> new TempGroupMember(rs.getLong("target_id"), rs.getBoolean("reanalysis_required"),
                        parseRoles(rs.getString("roles"))), requestId, groupId);
    }

    /**
     * 임시 그룹이 참조하는 근거를 조회한다.
     *
     * @param requestId 분석 요청 ID
     * @param groupId 임시 그룹 ID
     * @return 근거 참조 목록
     */
    public List<EvidenceRef> findGroupEvidence(long requestId, long groupId) {
        // 임시 그룹에 연결된 근거 ID를 가져온다. 행마다 확정 근거와 임시 근거 중 하나만 값이 있다.
        return jdbc.query("""
                SELECT evidence_id, temp_evidence_id FROM temp_group_evidence
                WHERE request_id = ? AND temp_group_id = ? ORDER BY id""",
                rowMapper(EvidenceRef.class), requestId, groupId);
    }

    /**
     * 특정 그룹화 세대의 완료 보고를 조회한다.
     *
     * @param requestId 분석 요청 ID
     * @param groupingRevision 그룹화 세대 번호
     * @return 완료 보고. 없으면 빈 값
     */
    public Optional<TempGroupingReport> findReport(long requestId, int groupingRevision) {
        // 해당 요청에서 특정 그룹화 세대의 완료 보고를 가져온다. 세대마다 최대 한 건이다.
        return jdbc.query("SELECT * FROM temp_grouping_report WHERE request_id = ? AND grouping_revision = ?",
                rowMapper(TempGroupingReport.class), requestId, groupingRevision).stream().findFirst();
    }

    /**
     * 완료 보고에 포함된 검토 대상을 조회한다.
     *
     * @param requestId 분석 요청 ID
     * @param reportId 완료 보고 ID
     * @return 검토 대상과 미소속 여부 목록
     */
    public List<GroupingReportTarget> findReportTargets(long requestId, long reportId) {
        // 완료 보고에 포함된 대상과 미소속 여부를 가져온다.
        return jdbc.query("""
                SELECT target_id, is_ungrouped AS ungrouped FROM temp_grouping_report_target
                WHERE request_id = ? AND report_id = ? ORDER BY target_id""",
                rowMapper(GroupingReportTarget.class), requestId, reportId);
    }

    /**
     * 완료 보고에 포함된 그룹을 조회한다.
     *
     * @param requestId 분석 요청 ID
     * @param reportId 완료 보고 ID
     * @return 임시 그룹 ID 목록
     */
    public List<Long> findReportGroupIds(long requestId, long reportId) {
        // 완료 보고에 포함된 그룹 ID를 가져온다.
        return jdbc.queryForList("""
                SELECT group_id FROM temp_grouping_report_group
                WHERE request_id = ? AND report_id = ? ORDER BY group_id""", Long.class, requestId, reportId);
    }

    /**
     * 쉼표로 이어진 역할 문자열을 enum 집합으로 바꾼다.
     *
     * @param roles 예: "CACHE,SHARED". 역할이 없으면 null
     * @return 역할 집합. null이면 빈 집합
     */
    private static Set<ProgramTargetRole> parseRoles(String roles) {
        return roles == null ? Set.of()
                : Arrays.stream(roles.split(",")).map(ProgramTargetRole::valueOf).collect(Collectors.toSet());
    }
}
