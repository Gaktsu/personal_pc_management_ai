package com.aiagent.mcpserver;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;

import com.aiagent.core.program.InstalledProgramRecorder;
import com.aiagent.core.program.InstalledProgramScanner;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.util.ClassUtils;

@SpringBootTest
class McpServerApplicationTest {

    @TempDir
    static Path tempDir;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    AbstractPlatformTransactionManager transactionManager;

    @Autowired
    InstalledProgramScanner programScanner;

    @Autowired
    InstalledProgramRecorder programRecorder;

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        registry.add("pc-agent.database.path", () -> tempDir.resolve("app.db"));
    }

    @Test
    void MCP_서버는_마이그레이션하거나_DB를_만들지_않는다() {
        assertThat(ClassUtils.isPresent("org.flywaydb.core.Flyway", getClass().getClassLoader())).isFalse();
        assertThatThrownBy(() -> jdbc.queryForObject("SELECT 1", Integer.class))
                .hasStackTraceContaining("SQLITE_CANTOPEN");
        assertThat(Files.exists(tempDir.resolve("app.db"))).isFalse();
    }

    /** 이 설정의 실제 효과는 application의 CommitFailureTest가 검증한다. */
    @Test
    void 커밋에_실패하면_롤백하도록_설정되어_있다() {
        assertThat(transactionManager.isRollbackOnCommitFailure()).isTrue();
    }
}
