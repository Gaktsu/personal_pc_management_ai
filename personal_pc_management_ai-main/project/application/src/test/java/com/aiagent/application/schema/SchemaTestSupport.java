package com.aiagent.application.schema;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import javax.sql.DataSource;

import com.aiagent.core.database.DatabaseConfiguration;
import com.aiagent.core.database.DatabaseProperties;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** 테스트마다 임시 디렉토리에 새 DB를 만들고 실제 마이그레이션을 적용한다. */
abstract class SchemaTestSupport {

    record Column(String table, String name, String type, boolean notNull, boolean primaryKey, boolean check) {
    }

    @TempDir
    Path tempDir;

    DataSource dataSource;
    JdbcTemplate jdbc;
    TransactionTemplate transaction;

    @BeforeEach
    void migrateTemporaryDatabase() {
        dataSource = new DatabaseConfiguration()
                .dataSource(new DatabaseProperties(tempDir.resolve("test.db"), 5000, true));
        jdbc = new JdbcTemplate(dataSource);
        transaction = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        flyway().migrate();
    }

    Flyway flyway() {
        return Flyway.configure().dataSource(dataSource).load();
    }

    void loadFixture() {
        loadFixture("fixture.sql");
        loadFixture("fixture-v6.sql");
        loadFixture("fixture-v7.sql");
    }

    void loadFixture(String resource) {
        // 한 줄이 한 문장이다. ScriptUtils는 Windows 경로의 역슬래시를 이스케이프 문자로 처리하므로 사용하지 않는다.
        transaction.executeWithoutResult(status -> lines(resource).stream()
                .filter(line -> !line.startsWith("--")).forEach(jdbc::update));
    }

    List<String> tables() {
        return jdbc.queryForList("""
                SELECT name FROM sqlite_master
                WHERE type = 'table' AND name NOT LIKE 'sqlite_%' AND name <> 'flyway_schema_history'
                ORDER BY name""", String.class);
    }

    /** 전체 테이블의 모든 행. 변경 여부 비교에 사용한다. */
    Map<String, List<Map<String, Object>>> snapshot() {
        Map<String, List<Map<String, Object>>> rows = new TreeMap<>();
        transaction.executeWithoutResult(status -> tables().forEach(
                table -> rows.put(table, jdbc.queryForList("SELECT * FROM " + table + " ORDER BY rowid"))));
        return rows;
    }

    static List<String> lines(String resource) {
        try {
            return new ClassPathResource("schema/" + resource).getContentAsString(StandardCharsets.UTF_8)
                    .lines().filter(line -> !line.isBlank() && !line.startsWith("#")).toList();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    static List<Column> expectedColumns() {
        return lines("expected-columns.txt").stream().map(line -> line.split("\\|"))
                .map(c -> new Column(c[0], c[1], c[2], c[3].equals("1"), c[4].equals("1"), c[5].equals("1")))
                .toList();
    }
}
