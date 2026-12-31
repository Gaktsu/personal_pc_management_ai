package com.aiagent.core.repository;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import com.aiagent.core.model.*;
import com.aiagent.core.testing.TestDatabase;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;

/** Java enum의 값과 DDL의 CHECK 목록이 어긋나지 않는지 확인한다. */
class StatusCodeConsistencyTest {

    private static final Pattern CODE_LIST = Pattern.compile("CHECK \\((\\w+) IN \\(('[^)]*)\\)\\)");

    private static final Map<String, Class<? extends Enum<?>>> ENUMS = Map.ofEntries(
            Map.entry("analysis_batch.stage", BatchStage.class),
            Map.entry("analysis_batch.status", BatchStatus.class),
            Map.entry("analysis_request.collection_status", CollectionStatus.class),
            Map.entry("analysis_request.end_type", EndType.class),
            Map.entry("analysis_request.status", RequestStatus.class),
            Map.entry("analysis_result.decision_status", DecisionStatus.class),
            Map.entry("analysis_result.validity_status", ResultValidity.class),
            Map.entry("evidence.type", EvidenceType.class),
            Map.entry("evidence.validity_status", EvidenceValidity.class),
            Map.entry("external_search_usage.period_type", SearchUsagePeriod.class),
            Map.entry("program_metadata.installation_status", InstallationStatus.class),
            Map.entry("program_target.validity_status", LinkValidity.class),
            Map.entry("program_target_role.relationship_type", ProgramTargetRole.class),
            Map.entry("relationship.validity_status", LinkValidity.class),
            Map.entry("request_budget.scope_type", BudgetScope.class),
            Map.entry("request_target.analysis_status", TargetAnalysisStatus.class),
            Map.entry("request_target.scope_type", RequestScope.class),
            Map.entry("target.registration_status", RegistrationStatus.class),
            Map.entry("target.type", TargetType.class),
            Map.entry("target_metadata.protection_status", ProtectionStatus.class),
            Map.entry("temp_analysis_result.decision_status", DecisionStatus.class),
            Map.entry("temp_analysis_result.review_status", ResultReviewStatus.class),
            Map.entry("temp_evidence.type", EvidenceType.class),
            Map.entry("temp_evidence.validity_status", EvidenceValidity.class),
            Map.entry("temp_group.review_status", SubmissionReviewStatus.class),
            Map.entry("temp_group_target_role.relationship_type", ProgramTargetRole.class),
            Map.entry("temp_grouping_report.validation_status", ReportValidationStatus.class),
            Map.entry("temp_program_observation.installation_status", InstallationStatus.class),
            Map.entry("temp_program_observation.change_status", ProgramChangeStatus.class),
            Map.entry("temp_program_source.source", ProgramSource.class),
            Map.entry("temp_relationship.review_status", SubmissionReviewStatus.class),
            Map.entry("temp_target_metadata.change_status", ChangeStatus.class),
            Map.entry("temp_target_metadata.coverage_status", CoverageStatus.class),
            Map.entry("temp_target_metadata.protection_status", ProtectionStatus.class),
            Map.entry("temp_target_metadata.scan_status", ScanStatus.class));

    /** 설계상 enum의 일부 값만 허용하는 컬럼 */
    private static final Map<String, List<String>> SUBSETS = Map.of(
            "program.registration_status", List.of("PROVISIONAL", "CONFIRMED"),
            "target_metadata.coverage_status", List.of("COMPLETE", "PROTECTED_EXCLUDED"),
            "temp_program_source.scan_status", List.of("SUCCESS", "PARTIAL_SUCCESS", "FAILED"));

    @TempDir
    Path tempDir;

    @Test
    void Java_enum과_DB_CHECK_목록이_일치한다() {
        JdbcTemplate jdbc = new JdbcTemplate(TestDatabase.create(tempDir.resolve("test.db")));
        Map<String, List<String>> actual = new java.util.TreeMap<>();
        jdbc.query("SELECT name, sql FROM sqlite_master WHERE type = 'table' AND sql IS NOT NULL", rs -> {
            Matcher matcher = CODE_LIST.matcher(rs.getString("sql"));
            while (matcher.find()) {
                actual.put(rs.getString("name") + "." + matcher.group(1),
                        List.of(matcher.group(2).replace("'", "").split(", ")));
            }
        });

        Map<String, List<String>> expected = new java.util.TreeMap<>(SUBSETS);
        ENUMS.forEach((column, type) -> expected.put(column,
                Arrays.stream(type.getEnumConstants()).map(Enum::name).collect(Collectors.toList())));
        assertThat(actual).isEqualTo(expected);
    }
}
