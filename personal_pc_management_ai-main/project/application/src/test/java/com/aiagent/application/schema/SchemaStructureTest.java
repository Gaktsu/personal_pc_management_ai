package com.aiagent.application.schema;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Test;

class SchemaStructureTest extends SchemaTestSupport {

    @Test
    void 마이그레이션은_한_번만_적용되고_재실행해도_변하지_않는다() {
        assertThat(jdbc.queryForList("SELECT version FROM flyway_schema_history WHERE success = 1", String.class))
                .containsExactly("1", "2", "3", "4", "5", "6", "7");
        loadFixture();
        var before = snapshot();

        assertThat(flyway().migrate().migrationsExecuted).isZero();
        flyway().validate();

        assertThat(snapshot()).isEqualTo(before);
    }

    @Test
    void 테이블과_컬럼이_설계와_일치한다() {
        List<String> expected = expectedColumns().stream()
                .map(c -> describe(c.table(), c.name(), c.type(), c.notNull(), c.primaryKey())).toList();
        List<String> actual = new ArrayList<>();
        for (String table : tables()) {
            jdbc.query("SELECT * FROM pragma_table_info(?)", rs -> {
                actual.add(describe(table, rs.getString("name"), rs.getString("type"),
                        rs.getBoolean("notnull"), rs.getInt("pk") > 0));
            }, table);
        }

        assertThat(tables()).hasSize(36);
        assertThat(actual).containsExactlyInAnyOrderElementsOf(expected);
    }

    @Test
    void 외래_키와_삭제_정책이_설계와_일치한다() {
        List<String> actual = new ArrayList<>();
        for (String table : tables()) {
            jdbc.queryForList("SELECT * FROM pragma_foreign_key_list(?) ORDER BY id, seq", table).stream()
                    .collect(Collectors.groupingBy(row -> row.get("id")))
                    .values().forEach(fk -> actual.add("%s(%s)->%s(%s) %s".formatted(table, join(fk, "from"),
                            fk.getFirst().get("table"), join(fk, "to"), fk.getFirst().get("on_delete"))));
        }

        assertThat(actual).containsExactlyInAnyOrderElementsOf(lines("expected-foreign-keys.txt"));
    }

    @Test
    void 인덱스가_설계와_일치한다() {
        List<String> actual = new ArrayList<>();
        for (String table : tables()) {
            for (var index : jdbc.queryForList("SELECT * FROM pragma_index_list(?) WHERE origin <> 'pk'", table)) {
                var columns = jdbc.queryForList("SELECT * FROM pragma_index_info(?) ORDER BY seqno", index.get("name"));
                actual.add(table + "(" + join(columns, "name") + ")"
                        + (((Number) index.get("unique")).intValue() == 1 ? " UNIQUE" : "")
                        + (((Number) index.get("partial")).intValue() == 1 ? " PARTIAL" : ""));
            }
        }

        assertThat(actual).containsExactlyInAnyOrderElementsOf(lines("expected-indexes.txt"));
    }

    @Test
    void 삭제된_ID는_재사용하지_않는다() {
        assertThat(jdbc.queryForList(
                "SELECT name FROM sqlite_master WHERE type = 'table' AND sql LIKE '%AUTOINCREMENT%'"
                        + " AND name <> 'flyway_schema_history'", String.class))
                .containsExactlyInAnyOrder("target", "program", "evidence", "analysis_result", "relationship",
                        "analysis_request", "analysis_batch", "temp_analysis_result", "temp_evidence",
                        "temp_relationship", "temp_group", "temp_grouping_report");

        String insert = "INSERT INTO program (name, registration_status) VALUES ('p', 'CONFIRMED')";
        jdbc.update(insert);
        long first = jdbc.queryForObject("SELECT max(id) FROM program", Long.class);
        jdbc.update("DELETE FROM program");
        jdbc.update(insert);

        assertThat(jdbc.queryForObject("SELECT max(id) FROM program", Long.class)).isGreaterThan(first);
    }

    @Test
    void 데이터를_채운_DB가_무결성_검사를_통과한다() {
        loadFixture();

        assertThat(snapshot().values()).noneMatch(List::isEmpty);
        assertThat(jdbc.queryForList("PRAGMA integrity_check", String.class)).containsExactly("ok");
        assertThat(jdbc.queryForList("PRAGMA foreign_key_check")).isEmpty();
    }

    private static String describe(String table, String column, String type, boolean notNull, boolean pk) {
        return table + "." + column + " " + type + (notNull ? " NOT NULL" : "") + (pk ? " PK" : "");
    }

    private static String join(List<Map<String, Object>> rows, String key) {
        return rows.stream().map(row -> String.valueOf(row.get(key))).collect(Collectors.joining(","));
    }
}
