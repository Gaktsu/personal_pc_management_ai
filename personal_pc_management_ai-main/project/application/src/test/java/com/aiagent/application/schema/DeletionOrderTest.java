package com.aiagent.application.schema;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.IntSupplier;

import javax.sql.DataSource;

import com.aiagent.application.repository.IdentifierRepository;
import com.aiagent.application.repository.RequestCleanupRepository;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.JdbcTemplate;

/** 설계 5.7 확정 트랜잭션과 5.9 명시 삭제 순서를 실제 엔진에서 검증한다. */
class DeletionOrderTest extends SchemaTestSupport {

    private static final List<String> CONFIRMED_TABLES = List.of("program_metadata", "target_metadata",
            "analysis_result", "evidence", "analysis_evidence", "program_target", "program_target_role",
            "program_target_evidence", "relationship", "relationship_target", "relationship_evidence");

    /** target 3(디렉토리)이 같은 경로의 파일 target 10으로 교체된 상황의 확정 반영 */
    private static final List<String> PROMOTE = List.of(
            "UPDATE target SET registration_status = 'RETIRING' WHERE id IN (3, 4)",
            "UPDATE target SET registration_status = 'CONFIRMED', created_request_id = NULL WHERE id = 10",
            "INSERT INTO target_metadata VALUES (10, NULL, 'GENERAL', 't', 0, 'c', 'm', 70, 'd', 'COMPLETE')",
            "INSERT INTO relationship VALUES (2, 'k', 'example', 'r', 'VALID')",
            "INSERT INTO relationship_target VALUES (2, 2, 'OWNER'), (2, 10, 'CACHE')",
            "INSERT INTO evidence VALUES (3, 'RELATIONSHIP', 's', 'c', NULL, NULL, NULL, 't', 'VALID', 2)",
            "INSERT INTO analysis_result VALUES (3, 10, 'p', 'CANDIDATE', 'f', 'i', 's', 't', 'm', 'd', 'c', 'VALID', 'm', 'd', 'c', 't', 70)",
            "INSERT INTO analysis_evidence VALUES (3, 3)",
            "INSERT INTO program_target VALUES (1, 10, 'r', 'VALID')",
            "UPDATE evidence SET validity_status = 'CHANGED' WHERE source_target_id IN (3, 4)",
            "UPDATE analysis_result SET validity_status = 'NEEDS_REVIEW' WHERE id = 1",
            "DELETE FROM analysis_evidence WHERE analysis_result_id = 2",
            "DELETE FROM analysis_result WHERE target_id IN (3, 4)",
            "DELETE FROM target_metadata WHERE target_id IN (3, 4)");

    /** 실행한 SQL과 변경한 행 수를 기록하고, 지정한 단계에서 오류를 일으킨다. */
    private static final class StepJdbcTemplate extends JdbcTemplate {

        final Map<String, Integer> changes = new LinkedHashMap<>();
        private final int failingStep;

        StepJdbcTemplate(DataSource dataSource, int failingStep) {
            super(dataSource);
            this.failingStep = failingStep;
        }

        @Override
        public int update(String sql) {
            return record(sql, () -> super.update(sql));
        }

        @Override
        public int update(String sql, Object... args) {
            return record(sql, () -> super.update(sql, args));
        }

        private int record(String sql, IntSupplier update) {
            if (changes.size() == failingStep) {
                throw new IllegalStateException("주입한 오류: " + sql);
            }
            int count = update.getAsInt();
            changes.put(sql, count);
            return count;
        }
    }

    @BeforeEach
    void load() {
        loadFixture();
    }

    @Test
    void 중단된_요청을_정리해도_확정_데이터는_변하지_않는다() {
        var before = snapshot();

        abort(new StepJdbcTemplate(dataSource, -1));

        var after = snapshot();
        CONFIRMED_TABLES.forEach(table -> assertThat(after.get(table)).as(table).isEqualTo(before.get(table)));
        assertThat(ids("target")).containsExactly(1, 2, 3, 4, 20);
        assertThat(ids("program")).containsExactly(1);
        assertOnlyRequestTwoRemains(after);
    }

    @Test
    void 확정_반영과_임시_정리를_한_트랜잭션에서_처리한다() {
        confirm(new StepJdbcTemplate(dataSource, -1));

        assertThat(ids("target")).containsExactly(1, 2, 10, 20);
        assertThat(jdbc.queryForObject("SELECT id FROM target WHERE absolute_path = 'C:\\old'", Integer.class))
                .isEqualTo(10);
        // 다른 판단이 사용하는 근거는 출처 ID만 비워지고 출처 문자열과 지문은 유지된다.
        assertThat(jdbc.queryForMap("SELECT source_target_id, source, content_hash, validity_status FROM evidence WHERE id = 1"))
                .containsEntry("source_target_id", null).containsEntry("source", "metadata:C:\\old")
                .containsEntry("content_hash", "h").containsEntry("validity_status", "CHANGED");
        assertThat(jdbc.queryForList("SELECT evidence_id FROM analysis_evidence WHERE analysis_result_id = 1", Integer.class))
                .containsExactly(1, 2);
        assertOnlyRequestTwoRemains(snapshot());
    }

    /** 부모를 먼저 삭제하면 자식이 CASCADE로 사라져, 자식 테이블의 DELETE가 지운 행 수가 줄어든다. */
    @Test
    void 요청의_모든_행을_CASCADE가_아니라_명시한_순서로_삭제한다() {
        Map<String, Integer> expected = new TreeMap<>();
        snapshot().forEach((table, rows) -> {
            int count = (int) rows.stream().filter(row -> Integer.valueOf(1).equals(row.get("request_id"))).count();
            if (count > 0) {
                expected.put("DELETE FROM " + table + " WHERE request_id = ?", count);
            }
        });
        assertThat(expected).hasSize(21);
        StepJdbcTemplate steps = new StepJdbcTemplate(dataSource, -1);

        abort(steps);

        assertThat(steps.changes).containsAllEntriesOf(expected);
    }

    @Test
    void 어느_단계에서_실패해도_전체를_롤백한다() {
        var before = snapshot();
        StepJdbcTemplate counting = new StepJdbcTemplate(dataSource, -1);
        transaction.executeWithoutResult(status -> {
            applyConfirmation(counting);
            status.setRollbackOnly();
        });
        assertThat(counting.changes).hasSizeGreaterThan(20);

        for (int step = 0; step < counting.changes.size(); step++) {
            StepJdbcTemplate failing = new StepJdbcTemplate(dataSource, step);
            assertThatThrownBy(() -> confirm(failing)).hasMessageContaining("주입한 오류");
            assertThat(snapshot()).as("failure at step " + step).isEqualTo(before);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {
            // 임시 참조가 남아 있는 상태
            "DELETE FROM temp_group WHERE id = 1",
            "DELETE FROM temp_relationship WHERE id = 1",
            "DELETE FROM request_target WHERE request_id = 1 AND target_id = 10",
            "DELETE FROM evidence WHERE id = 2",
            "DELETE FROM program WHERE id = 2",
            "DELETE FROM target WHERE id = 11",
            "DELETE FROM analysis_request WHERE id = 1",
            // 확정 참조가 남아 있는 상태
            "DELETE FROM target WHERE id = 1",
            "DELETE FROM analysis_result WHERE id = 1",
            "DELETE FROM program_target WHERE target_id = 2",
            "DELETE FROM relationship WHERE id = 1",
            "DELETE FROM evidence WHERE id = 1"})
    void 참조가_남아_있는_행은_삭제할_수_없다(String sql) {
        var before = snapshot();

        assertThatThrownBy(() -> jdbc.update(sql)).hasStackTraceContaining("FOREIGN KEY constraint failed");

        assertThat(snapshot()).isEqualTo(before);
    }

    @Test
    void 임시_근거가_참조하는_확정_관계는_삭제할_수_없다() {
        jdbc.update("INSERT INTO relationship VALUES (9, 'k9', 'example', 'r', 'VALID')");
        jdbc.update("INSERT INTO temp_evidence (id, request_id, type, source, content, collected_at, source_relationship_id)"
                + " VALUES (9, 1, 'RELATIONSHIP', 's', 'c', 't', 9)");

        assertThatThrownBy(() -> jdbc.update("DELETE FROM relationship WHERE id = 9"))
                .hasStackTraceContaining("FOREIGN KEY constraint failed");
    }

    @Test
    void 출처나_부모가_삭제되면_참조만_NULL로_바뀐다() {
        jdbc.update("INSERT INTO relationship VALUES (9, 'k9', 'example', 'r', 'VALID')");
        jdbc.update("INSERT INTO program VALUES (9, 'p9', NULL, 'CONFIRMED')");
        jdbc.update("INSERT INTO target VALUES (8, NULL, 'parent', 'DIRECTORY', 'CONFIRMED', NULL, 'E:\\', NULL)");
        jdbc.update("INSERT INTO target VALUES (9, 8, 'child', 'FILE', 'CONFIRMED', NULL, 'E:\\child', NULL)");
        jdbc.update("INSERT INTO evidence VALUES (9, 'RELATIONSHIP', 'src', 'c', 8, 9, 'h', 't', 'VALID', 9)");

        jdbc.update("DELETE FROM relationship WHERE id = 9");
        jdbc.update("DELETE FROM program WHERE id = 9");
        jdbc.update("DELETE FROM target WHERE id = 8");

        assertThat(jdbc.queryForObject("SELECT parent_id FROM target WHERE id = 9", Integer.class)).isNull();
        assertThat(jdbc.queryForMap("SELECT * FROM evidence WHERE id = 9"))
                .containsEntry("source_target_id", null).containsEntry("source_program_id", null)
                .containsEntry("source_relationship_id", null).containsEntry("source", "src");
    }

    @Test
    void 삭제를_막는_참조가_없으면_요청의_하위_행이_함께_삭제된다() {
        execute(List.of(
                "DELETE FROM temp_grouping_report_group WHERE request_id = 1",
                "DELETE FROM temp_evidence WHERE request_id = 1",
                "UPDATE target SET registration_status = 'RETIRING', created_request_id = NULL WHERE created_request_id = 1",
                "UPDATE program SET registration_status = 'CONFIRMED', created_request_id = NULL WHERE created_request_id = 1",
                "DELETE FROM analysis_request WHERE id = 1"));

        assertOnlyRequestTwoRemains(snapshot());
    }

    private void abort(JdbcTemplate steps) {
        transaction.executeWithoutResult(status -> new RequestCleanupRepository(steps).deleteRequest(1));
    }

    private void confirm(JdbcTemplate steps) {
        transaction.executeWithoutResult(status -> applyConfirmation(steps));
    }

    /** 확정 반영은 SQL로 준비하고, 삭제는 FinalizationApplier와 같은 순서로 운영 Repository를 호출한다. */
    private void applyConfirmation(JdbcTemplate steps) {
        PROMOTE.forEach(jdbc::update);
        RequestCleanupRepository cleanup = new RequestCleanupRepository(steps);
        cleanup.deleteTemporaryData(1);
        new IdentifierRepository(steps).deleteRetiringTargets();
        cleanup.deleteRequestRow(1);
    }

    private void execute(List<String> statements) {
        transaction.executeWithoutResult(status -> statements.forEach(jdbc::update));
    }

    private List<Integer> ids(String table) {
        return jdbc.queryForList("SELECT id FROM " + table + " ORDER BY id", Integer.class);
    }

    private void assertOnlyRequestTwoRemains(Map<String, List<Map<String, Object>>> rows) {
        rows.forEach((table, tableRows) -> {
            if (tableRows.stream().anyMatch(row -> row.containsKey("request_id"))) {
                assertThat(tableRows).as(table).allSatisfy(row -> assertThat(row).containsEntry("request_id", 2));
            }
        });
        assertThat(ids("analysis_request")).containsExactly(2);
        assertThat(rows.get("request_target")).hasSize(1);
        assertThat(rows.get("temp_evidence")).hasSize(1);
        assertThat(jdbc.queryForList("PRAGMA foreign_key_check")).isEmpty();
        assertThat(jdbc.queryForList("PRAGMA integrity_check", String.class)).containsExactly("ok");
    }
}
