package com.aiagent.application.schema;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.util.List;

import com.aiagent.core.database.DatabaseConfiguration;
import com.aiagent.core.database.DatabaseProperties;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;

/** 데이터가 있는 이전 버전의 DB를 최신 버전으로 올려도 기존 데이터가 유지되는지 확인한다. */
class MigrationUpgradeTest extends SchemaTestSupport {

    @TempDir
    Path upgradeDir;

    @BeforeEach
    void createOldDatabase() {
        dataSource = new DatabaseConfiguration()
                .dataSource(new DatabaseProperties(upgradeDir.resolve("v1.db"), 5000, true));
        jdbc = new JdbcTemplate(dataSource);
        transaction.setTransactionManager(new org.springframework.jdbc.datasource.DataSourceTransactionManager(dataSource));
        Flyway.configure().dataSource(dataSource).target("1").load().migrate();
        loadFixture("fixture.sql");
    }

    @Test
    void 진행_중이던_취소와_근거를_안전한_상태로_이어받는다() {
        Flyway.configure().dataSource(dataSource).target("2").load().migrate();
        jdbc.update("UPDATE analysis_request SET status = 'ENDED', cancel_requested_at = 't' WHERE id = 1");
        jdbc.update("UPDATE analysis_request SET status = 'ENDED' WHERE id = 2");

        flyway().migrate();

        assertThat(jdbc.queryForList("SELECT end_type FROM analysis_request ORDER BY id", String.class))
                .containsExactly("CANCEL", null);
        assertThat(jdbc.queryForList("SELECT DISTINCT source_metadata_hash FROM temp_evidence", String.class))
                .as("수집 당시 지문을 알 수 없음").containsExactly((String) null);
    }

    @Test
    void V1에서_올려도_기존_데이터와_ID_순서를_유지한다() {
        jdbc.update("INSERT INTO temp_evidence VALUES (50, 1, 'METADATA', 's', 'c', NULL, NULL, 't', NULL, NULL, NULL)");
        jdbc.update("DELETE FROM temp_evidence WHERE id = 50");
        var before = snapshot();

        assertThat(flyway().migrate().migrationsExecuted).isEqualTo(6);

        var after = snapshot();
        after.get("analysis_request").forEach(row -> {
            assertThat(row.remove("cancel_requested_at")).isNull();
            assertThat(row.remove("end_type")).isNull();
            assertThat(row.remove("collection_status")).as("탐색을 마쳤는지 알 수 없음").isEqualTo("NOT_STARTED");
        });
        for (String table : List.of("target", "temp_target_metadata")) {
            after.get(table).forEach(row -> assertThat(row.remove("volume_id")).as("장치를 알 수 없음").isNull());
        }
        after.get("temp_target_metadata").forEach(row -> {
            assertThat(row.remove("protected_bytes")).isEqualTo(0);
            assertThat(row.remove("contains_guarded")).isEqualTo(0);
        });
        after.get("temp_evidence").forEach(row -> {
            assertThat(row.remove("validity_status")).isEqualTo("VALID");
            for (String hash : List.of("source_metadata_hash", "source_direct_hash", "source_coverage_hash")) {
                assertThat(row.remove(hash)).isNull();
            }
        });
after.get("program_metadata").forEach(row -> assertThat(row.remove("registrations")).as("등록 위치를 알 수 없음").isNull());
after.get("temp_program_observation").forEach(row -> {
    assertThat(row.remove("registrations")).isNull();
    assertThat(row.remove("change_status")).isEqualTo("UNKNOWN");
});
assertThat(after.remove("temp_program_source")).isEmpty();
assertThat(after.remove("external_search_usage")).isEmpty();
assertThat(after).isEqualTo(before);
        assertThat(jdbc.queryForObject("INSERT INTO temp_evidence (request_id, type, source, content, collected_at)"
                + " VALUES (1, 'METADATA', 's', 'c', 't') RETURNING id", Long.class)).isEqualTo(51);
        assertThat(jdbc.queryForList("PRAGMA foreign_key_check")).isEmpty();
        assertThat(jdbc.queryForList("PRAGMA integrity_check", String.class)).containsExactly("ok");
    }
}
