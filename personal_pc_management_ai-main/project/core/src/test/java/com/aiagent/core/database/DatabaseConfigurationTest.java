package com.aiagent.core.database;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;

import javax.sql.DataSource;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

class DatabaseConfigurationTest {

    @TempDir
    Path tempDir;

    @Test
    void 모든_연결에_필수_설정이_적용된다() {
        runner("pc-agent.database.create-if-missing=true").run(context -> {
            DataSource dataSource = context.getBean(DataSource.class);
            try (Connection first = dataSource.getConnection(); Connection second = dataSource.getConnection()) {
                for (Connection connection : new Connection[] {first, second}) {
                    assertThat(pragma(connection, "foreign_keys")).isEqualTo("1");
                    assertThat(pragma(connection, "busy_timeout")).isEqualTo("5000");
                    assertThat(pragma(connection, "journal_mode")).isEqualTo("delete");
                }
            }
        });
    }

    @Test
    void 잠금_대기_시간을_설정할_수_있고_그만큼_기다린다() {
        runner("pc-agent.database.create-if-missing=true", "pc-agent.database.busy-timeout-ms=300").run(context -> {
            DataSource dataSource = context.getBean(DataSource.class);
            try (Connection writer = dataSource.getConnection(); Connection blocked = dataSource.getConnection()) {
                execute(writer, "CREATE TABLE t (id INTEGER)");
                execute(writer, "BEGIN IMMEDIATE");
                long start = System.nanoTime();

                assertThatThrownBy(() -> execute(blocked, "INSERT INTO t VALUES (1)"))
                        .isInstanceOf(SQLException.class).hasMessageContaining("SQLITE_BUSY");

                assertThat(Duration.ofNanos(System.nanoTime() - start)).isGreaterThanOrEqualTo(Duration.ofMillis(250));
                execute(writer, "ROLLBACK");
                execute(blocked, "INSERT INTO t VALUES (1)");
            }
        });
    }

    @Test
    void 기본_설정에서는_없는_DB를_만들지_않는다() {
        runner().run(context -> {
            assertThatThrownBy(() -> context.getBean(DataSource.class).getConnection())
                    .isInstanceOf(SQLException.class);
            assertThat(Files.exists(tempDir.resolve("test.db"))).isFalse();
        });
    }

    @Test
    void 상대_경로는_거부한다() {
        assertThatThrownBy(() -> new DatabaseProperties(Path.of("data/agent.db"), 5000, false))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("절대 경로");
    }

    @Test
    void 기본_DB_경로는_사용자_폴더의_절대_경로이다() {
        assertThat(new DatabaseProperties(null, 5000, false).path())
                .isEqualTo(Path.of(System.getProperty("user.home"), ".pc-cleanup-agent", "pc-cleanup-agent.db"));
    }

    private ApplicationContextRunner runner(String... properties) {
        return new ApplicationContextRunner().withUserConfiguration(DatabaseConfiguration.class)
                .withPropertyValues("pc-agent.database.path=" + tempDir.resolve("test.db"))
                .withPropertyValues(properties);
    }

    private static String pragma(Connection connection, String name) throws SQLException {
        try (Statement statement = connection.createStatement(); var rs = statement.executeQuery("PRAGMA " + name)) {
            return rs.getString(1);
        }
    }

    private static void execute(Connection connection, String sql) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }
}
