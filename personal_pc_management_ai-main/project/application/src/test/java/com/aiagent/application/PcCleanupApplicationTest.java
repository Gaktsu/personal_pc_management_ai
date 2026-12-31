package com.aiagent.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@SpringBootTest
class PcCleanupApplicationTest {

    @TempDir
    static Path tempDir;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    PlatformTransactionManager transactionManager;

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        registry.add("pc-agent.database.path", () -> tempDir.resolve("nested/app.db"));
    }

    @Test
    void 앱을_시작하면_DB를_만들고_마이그레이션한다() {
        assertThat(jdbc.queryForObject("SELECT count(*) FROM flyway_schema_history WHERE success = 1", Integer.class))
                .isEqualTo(7);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM target", Integer.class)).isZero();
    }

    @Test
    void 트랜잭션_도중_실패하면_모두_롤백한다() {
        assertThatThrownBy(() -> new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            jdbc.update("INSERT INTO program (name, registration_status) VALUES ('p', 'CONFIRMED')");
            jdbc.update("INSERT INTO program_metadata VALUES (999, NULL, NULL, 'UNKNOWN', 't', NULL)");
        })).hasStackTraceContaining("FOREIGN KEY constraint failed");

        assertThat(jdbc.queryForObject("SELECT count(*) FROM program", Integer.class)).isZero();
    }
}
