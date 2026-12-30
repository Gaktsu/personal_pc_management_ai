package com.aiagent.core.database;

import java.nio.file.Path;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * application과 mcp-server가 함께 사용하는 DB 설정.
 *
 * @param path            DB 파일의 절대 경로. 두 프로세스는 작업 디렉토리가 다를 수 있으므로 상대 경로는 거부한다.
 * @param busyTimeoutMs   잠금 대기 시간(ms)
 * @param createIfMissing DB 파일이 없을 때 생성할지 여부. 스키마를 관리하는 application만 true로 설정한다.
 */
@ConfigurationProperties("pc-agent.database")
public record DatabaseProperties(
        Path path,
        @DefaultValue("5000") int busyTimeoutMs,
        @DefaultValue("false") boolean createIfMissing) {

    public DatabaseProperties {
        if (path == null) {
            path = Path.of(System.getProperty("user.home"), ".pc-cleanup-agent", "pc-cleanup-agent.db");
        }
        if (!path.isAbsolute()) {
            throw new IllegalArgumentException("DB 경로(pc-agent.database.path)는 절대 경로여야 합니다: " + path);
        }
        if (busyTimeoutMs < 0) {
            throw new IllegalArgumentException("잠금 대기 시간(pc-agent.database.busy-timeout-ms)은 0 이상이어야 합니다: " + busyTimeoutMs);
        }
    }
}
