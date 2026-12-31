package com.aiagent.application.schema;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;

import org.assertj.core.api.SoftAssertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** 정상 데이터(fixture)에서 한 가지만 위반시켜, 의도한 제약조건이 실제로 차단하는지 확인한다. */
class SchemaConstraintTest extends SchemaTestSupport {

    private static final String TEMP_METADATA = "UPDATE temp_target_metadata SET ";

    @BeforeEach
    void load() {
        loadFixture();
    }

    @Test
    void 모든_필수_컬럼은_NULL을_거부한다() {
        SoftAssertions softly = new SoftAssertions();
        expectedColumns().stream().filter(Column::notNull).forEach(c -> softly
                .assertThatThrownBy(() -> jdbc.update("UPDATE " + c.table() + " SET " + c.name() + " = NULL"))
                .as(c.toString())
                .hasStackTraceContaining(c.name().equals("id") || isRowIdForeignKey(c)
                        ? "SQLITE_" : "NOT NULL constraint failed: " + c.table() + "." + c.name()));
        softly.assertAll();
    }

    /** INTEGER PRIMARY KEY는 rowid 별칭이므로 NULL 갱신이 NOT NULL이 아닌 datatype mismatch로 차단된다. */
    private static boolean isRowIdForeignKey(Column c) {
        return List.of("program_metadata", "target_metadata").contains(c.table()) && c.primaryKey();
    }

    @Test
    void 모든_CHECK_컬럼은_잘못된_값을_거부한다() {
        SoftAssertions softly = new SoftAssertions();
        expectedColumns().stream().filter(Column::check).forEach(c -> {
            boolean undecidedCodes = c.name().equals("relationship_type")
                    && List.of("relationship", "temp_relationship").contains(c.table());
            String invalid = c.type().equals("INTEGER") ? "-1" : undecidedCodes ? "' '" : "'INVALID_CODE'";
            softly.assertThatThrownBy(() -> jdbc.update("UPDATE " + c.table() + " SET " + c.name() + " = " + invalid))
                    .as(c.toString())
                    .hasStackTraceContaining("CHECK constraint failed");
        });
        softly.assertAll();
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            # 타입 및 Boolean
            cannot store TEXT value in INTEGER column | UPDATE target_metadata SET size_bytes = 'abc'
            CHECK constraint failed | UPDATE request_target SET reanalysis_required = 2
            CHECK constraint failed | UPDATE temp_grouping_report_target SET is_ungrouped = 2
            # 임시 등록은 요청 ID 필수, 확정은 NULL
            ck_target_owner_request | UPDATE target SET created_request_id = NULL WHERE id = 10
            ck_target_owner_request | UPDATE target SET created_request_id = 1 WHERE id = 1
            ck_program_owner_request | UPDATE program SET created_request_id = NULL WHERE id = 2
            ck_program_owner_request | UPDATE program SET created_request_id = 1 WHERE id = 1
            CHECK constraint failed | UPDATE program SET registration_status = 'RETIRING' WHERE id = 1
            # 경로 부분 UNIQUE
            UNIQUE constraint failed: target.absolute_path | INSERT INTO target (id, parent_id, name, type, registration_status, created_request_id, absolute_path) VALUES (99, NULL, 'x', 'FILE', 'CONFIRMED', NULL, 'C:\\cache')
            UNIQUE constraint failed: target.created_request_id, target.absolute_path | INSERT INTO target (id, parent_id, name, type, registration_status, created_request_id, absolute_path) VALUES (99, NULL, 'x', 'FILE', 'PROVISIONAL', 1, 'C:\\old')
            # UNIQUE
            UNIQUE constraint failed: analysis_result.target_id | UPDATE analysis_result SET target_id = 2
            UNIQUE constraint failed: relationship.relationship_key | INSERT INTO relationship SELECT 99, relationship_key, relationship_type, reasoning, validity_status FROM relationship
            UNIQUE constraint failed: temp_analysis_result.request_id, temp_analysis_result.target_id | INSERT INTO temp_analysis_result SELECT 99, purpose, decision_status, confirmed_facts, inference, analysis_scope, analyzed_at, review_status, NULL, NULL, NULL, NULL, 'other', batch_id, request_id, target_id FROM temp_analysis_result
            UNIQUE constraint failed: temp_analysis_result.request_id, temp_analysis_result.submission_id | INSERT INTO temp_analysis_result SELECT 99, purpose, decision_status, confirmed_facts, inference, analysis_scope, analyzed_at, review_status, NULL, NULL, NULL, NULL, submission_id, batch_id, request_id, 2 FROM temp_analysis_result
            UNIQUE constraint failed: temp_relationship.request_id, temp_relationship.relationship_key | INSERT INTO temp_relationship VALUES (99, 1, 'example', 'r', 0, 'VALID', 'k', 'other', 1)
            UNIQUE constraint failed: temp_relationship.request_id, temp_relationship.submission_id | INSERT INTO temp_relationship VALUES (99, 1, 'example', 'r', 0, 'VALID', 'other', 's2', 1)
            UNIQUE constraint failed: temp_group.request_id, temp_group.program_id | INSERT INTO temp_group VALUES (99, 1, 1, 'r', 0, 'VALID', 'other', 2)
            UNIQUE constraint failed: temp_group.request_id, temp_group.submission_id | INSERT INTO temp_group VALUES (99, 1, 2, 'r', 0, 'VALID', 's3', 2)
            UNIQUE constraint failed: temp_grouping_report.request_id, temp_grouping_report.grouping_revision | INSERT INTO temp_grouping_report VALUES (99, 1, 't', 0, 'PENDING', 'other', 2)
            UNIQUE constraint failed: temp_grouping_report.request_id, temp_grouping_report.submission_id | INSERT INTO temp_grouping_report VALUES (99, 1, 't', 1, 'PENDING', 's4', 2)
            UNIQUE constraint failed: analysis_batch.request_id, analysis_batch.stage | INSERT INTO analysis_batch VALUES (99, 1, 'GROUPING', 0, 'PENDING', NULL, NULL, NULL)
            # 복합 PK
            UNIQUE constraint failed: submission_receipt | INSERT INTO submission_receipt VALUES (1, 's1', 'submit_group', 'other', '9')
            UNIQUE constraint failed: request_budget | INSERT INTO request_budget VALUES (1, 'QUERY', 5, 0, 'REQUEST', '1')
            UNIQUE constraint failed: program_target_role | INSERT INTO program_target_role VALUES (1, 2, 'CACHE')
            # 임시 근거 연결: 부분 UNIQUE와 XOR
            UNIQUE constraint failed: temp_analysis_evidence | INSERT INTO temp_analysis_evidence VALUES (99, 2, 1, 1, NULL)
            UNIQUE constraint failed: temp_analysis_evidence | INSERT INTO temp_analysis_evidence VALUES (99, NULL, 1, 1, 1)
            UNIQUE constraint failed: temp_relationship_evidence | INSERT INTO temp_relationship_evidence VALUES (99, 2, 1, 1, NULL)
            UNIQUE constraint failed: temp_relationship_evidence | INSERT INTO temp_relationship_evidence VALUES (99, NULL, 1, 1, 1)
            UNIQUE constraint failed: temp_group_evidence | INSERT INTO temp_group_evidence VALUES (99, 2, 1, 1, NULL)
            UNIQUE constraint failed: temp_group_evidence | INSERT INTO temp_group_evidence VALUES (99, NULL, 1, 1, 2)
            ck_temp_analysis_evidence_one_source | INSERT INTO temp_analysis_evidence VALUES (99, 1, 1, 1, 2)
            ck_temp_analysis_evidence_one_source | INSERT INTO temp_analysis_evidence VALUES (99, NULL, 1, 1, NULL)
            ck_temp_relationship_evidence_one_source | INSERT INTO temp_relationship_evidence VALUES (99, 1, 1, 1, 2)
            ck_temp_relationship_evidence_one_source | INSERT INTO temp_relationship_evidence VALUES (99, NULL, 1, 1, NULL)
            ck_temp_group_evidence_one_source | INSERT INTO temp_group_evidence VALUES (99, 1, 1, 1, 1)
            ck_temp_group_evidence_one_source | INSERT INTO temp_group_evidence VALUES (99, NULL, 1, 1, NULL)
            # 관계 유형 근거의 출처는 정확히 하나
            ck_temp_evidence_relationship_source | UPDATE temp_evidence SET source_temp_relationship_id = NULL WHERE id = 2
            ck_temp_evidence_relationship_source | UPDATE temp_evidence SET source_relationship_id = 1 WHERE id = 2
            # 존재하지 않는 부모
            FOREIGN KEY constraint failed | INSERT INTO analysis_result SELECT 99, 999, purpose, decision_status, confirmed_facts, inference, analysis_scope, analyzed_at, NULL, NULL, NULL, validity_status, NULL, NULL, NULL, NULL, NULL FROM analysis_result WHERE id = 1
            FOREIGN KEY constraint failed | INSERT INTO program_target_role VALUES (1, 3, 'CACHE')
            FOREIGN KEY constraint failed | INSERT INTO program_target_evidence VALUES (1, 3, 1)
            # 다른 요청의 행 참조 (복합 FK)
            FOREIGN KEY constraint failed | INSERT INTO analysis_batch_target VALUES (1, 3, 2)
            FOREIGN KEY constraint failed | INSERT INTO analysis_batch_target VALUES (1, 1, 20)
            FOREIGN KEY constraint failed | INSERT INTO temp_analysis_evidence VALUES (99, NULL, 1, 1, 3)
            FOREIGN KEY constraint failed | INSERT INTO temp_relationship_evidence VALUES (99, NULL, 1, 1, 3)
            FOREIGN KEY constraint failed | INSERT INTO temp_group_evidence VALUES (99, NULL, 1, 1, 3)
            FOREIGN KEY constraint failed | INSERT INTO temp_group_target VALUES (0, 1, 1, 20)
            FOREIGN KEY constraint failed | INSERT INTO temp_relationship_target VALUES (1, 1, 20, 'CACHE')
            FOREIGN KEY constraint failed | INSERT INTO temp_grouping_report_target VALUES (1, 1, 1, 20)
            FOREIGN KEY constraint failed | INSERT INTO temp_group VALUES (99, 1, 2, 'r', 0, 'VALID', 'other', 3)
            FOREIGN KEY constraint failed | UPDATE temp_evidence SET source_target_id = 20 WHERE id = 1
            FOREIGN KEY constraint failed | UPDATE temp_evidence SET request_id = 2, source_target_id = NULL WHERE id = 2
            # 배정되지 않은 묶음-대상에 대한 제출
            FOREIGN KEY constraint failed | UPDATE temp_analysis_result SET target_id = 3
            # 확정 메타데이터는 완전 관찰만 허용
            CHECK constraint failed | UPDATE target_metadata SET coverage_status = 'UNEXPECTED_MISSING'
            """)
    void 제약조건을_위반한_데이터를_거부한다(String expectedMessage, String sql) {
        assertThatThrownBy(() -> jdbc.update(sql)).hasStackTraceContaining(expectedMessage);
    }

    @Test
    void 탐색_상태와_관찰_범위는_정해진_조합만_허용한다() {
        List<String> allowed = List.of("SUCCESS/COMPLETE", "SUCCESS/PROTECTED_EXCLUDED",
                "PARTIAL_SUCCESS/UNEXPECTED_MISSING", "FAILED/UNEXPECTED_MISSING", "NOT_SCANNED/UNOBSERVED");
        SoftAssertions softly = new SoftAssertions();
        for (String scan : List.of("SUCCESS", "PARTIAL_SUCCESS", "FAILED", "NOT_SCANNED")) {
            for (String coverage : List.of("COMPLETE", "PROTECTED_EXCLUDED", "UNEXPECTED_MISSING", "UNOBSERVED")) {
                softly.assertThat(accepts(TEMP_METADATA + "change_status = 'UNKNOWN', scan_status = '" + scan
                                + "', coverage_status = '" + coverage + "' WHERE target_id = 10"))
                        .as(scan + "/" + coverage).isEqualTo(allowed.contains(scan + "/" + coverage));
            }
        }
        softly.assertAll();
    }

    @Test
    void 불완전한_탐색은_변경_없음이나_삭제로_저장할_수_없다() {
        String incomplete = TEMP_METADATA + "size_bytes = NULL, metadata_hash = NULL, direct_metadata_hash = NULL,"
                + " coverage_hash = NULL, scan_status = 'FAILED', coverage_status = 'UNEXPECTED_MISSING', change_status = ";

        assertThat(accepts(incomplete + "'UNKNOWN' WHERE target_id = 2")).isTrue();
        for (String change : List.of("'UNCHANGED'", "'DELETED_CONFIRMED'")) {
            assertThatThrownBy(() -> jdbc.update(incomplete + change + " WHERE target_id = 2"))
                    .hasStackTraceContaining("ck_temp_target_metadata_incomplete_scan");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"size_bytes", "metadata_hash", "direct_metadata_hash", "coverage_hash"})
    void 삭제가_확인된_대상에는_크기와_해시를_저장할_수_없다(String column) {
        assertThatThrownBy(() -> jdbc.update(TEMP_METADATA + column + " = '1' WHERE target_id = 3"))
                .hasStackTraceContaining("ck_temp_target_metadata_deleted");
    }

    @Test
    void 설계상_허용된_중복은_저장할_수_있다() {
        // 확정 경로와 임시 경로의 공존은 fixture의 target 3/10이, 복수 역할은 fixture의 역할 행이 이미 보여 준다.
        jdbc.update("INSERT INTO target (id, parent_id, name, type, registration_status, created_request_id, absolute_path) VALUES (30, NULL, 'old', 'FILE', 'PROVISIONAL', 2, 'C:\\old')");
        jdbc.update("UPDATE target SET registration_status = 'RETIRING' WHERE id = 3");
        jdbc.update("UPDATE target SET registration_status = 'CONFIRMED', created_request_id = NULL WHERE id = 10");
        jdbc.update("INSERT INTO temp_group VALUES (99, 1, 1, 'r', 1, 'VALID', 'next-revision', 2)");
        jdbc.update("INSERT INTO submission_receipt VALUES (2, 's1', 'submit_group', 'h', '9')");

        assertThat(jdbc.queryForList("PRAGMA foreign_key_check")).isEmpty();
    }

    private boolean accepts(String sql) {
        try {
            return jdbc.update(sql) == 1;
        } catch (RuntimeException e) {
            assertThat(e).hasStackTraceContaining("CHECK constraint failed");
            return false;
        }
    }
}
