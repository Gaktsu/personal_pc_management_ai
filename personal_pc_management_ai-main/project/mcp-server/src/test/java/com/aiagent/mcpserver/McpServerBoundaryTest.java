package com.aiagent.mcpserver;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.springframework.util.ClassUtils;

/** mcp-server가 사용할 수 있는 코드(core, mcp-server)에 확정 데이터 변경 기능이 없는지 확인한다. */
class McpServerBoundaryTest {

    private static final Pattern CONFIRMED_WRITE = Pattern.compile(
            "(INSERT\\s+INTO|UPDATE|DELETE\\s+FROM)\\s+(target_metadata|program_metadata|analysis_result|evidence"
                    + "|analysis_evidence|program_target|program_target_role|program_target_evidence|relationship"
                    + "|relationship_target|relationship_evidence)\\b");

    /** 식별자는 임시 등록(INSERT)만 허용하고 승격이나 삭제는 허용하지 않는다. */
    private static final Pattern IDENTIFIER_CHANGE = Pattern.compile("(UPDATE|DELETE\\s+FROM)\\s+(target|program)\\b");

    @Test
    void MCP_서버_코드에는_확정_데이터_변경_기능이_없다() throws IOException {
        for (Path root : List.of(Path.of("src/main/java"), Path.of("../core/src/main/java"))) {
            try (Stream<Path> files = Files.walk(root)) {
                List<Path> sources = files.filter(file -> file.toString().endsWith(".java")).toList();
                assertThat(sources).isNotEmpty();
                for (Path source : sources) {
                    assertThat(Files.readString(source)).as(source.toString())
                            .doesNotContainPattern(CONFIRMED_WRITE).doesNotContainPattern(IDENTIFIER_CHANGE);
                }
            }
        }
    }

    @Test
    void MCP_서버는_application_모듈에_의존하지_않는다() {
        assertThat(ClassUtils.isPresent("com.aiagent.application.PcCleanupApplication", getClass().getClassLoader())).isFalse();
    }
}
