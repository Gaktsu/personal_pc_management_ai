package com.aiagent.mcpserver.tool;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import com.aiagent.core.testing.TestData;
import com.aiagent.core.testing.TestDatabase;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** 실제 서버 프로세스를 실행해 표준 입출력으로 MCP 메시지를 주고받는다. */
@Timeout(value = 90, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class McpStdioServerTest {

    private static final JsonMapper JSON = new JsonMapper();

    @TempDir
    Path tempDir;

    private Process server;
    private BufferedWriter in;
    private BufferedReader out;
    private final List<String> stdout = new ArrayList<>();
    private int lastId;
    private Path root;
    private Path db;
    private JdbcTemplate jdbc;
    private TestData data;
    private long request;
    private long batch;
    private long target;

    private void prepare() throws IOException {
        root = Files.createDirectory(tempDir.toRealPath().resolve("root"));
        db = tempDir.resolve("stdio.db");
        jdbc = new JdbcTemplate(TestDatabase.create(db));
        data = new TestData(jdbc);
        request = data.request();
        target = data.provisionalTarget(request);
        data.allow(request, target);
        jdbc.update("UPDATE analysis_request SET root_path = ? WHERE id = ?", root.toString(), request);
        jdbc.update("UPDATE target SET absolute_path = ?, name = 'root' WHERE id = ?", root.toString(), target);
        jdbc.update("INSERT INTO temp_target_metadata VALUES (?, ?, NULL, 'GENERAL', '2026-12-30T00:00:00Z', 'COMPLETE', 0,"
                + " 'c', 'm', 5, 'd', 'SUCCESS', 'NEW_OBSERVATION', 'v', 0, 0)", request, target);
        batch = data.batch(request, target);
        data.limits(request, 3);
    }

    /** 이 세션의 요청과 묶음으로 서버를 시작하고 MCP 초기화를 마친다. */
    private void startSession(Path stderr) throws IOException {
        start(stderr, "--pc-agent.database.path=" + db, "--pc-agent.mcp.request-id=" + request,
                "--pc-agent.mcp.batch-id=" + batch);
        JsonNode initialized = call("initialize", """
                {"protocolVersion": "2025-06-18", "capabilities": {}, "clientInfo": {"name": "test", "version": "1"}}""");
        assertThat(initialized.at("/result/serverInfo/name").asString()).isEqualTo("pc-cleanup-mcp-server");
        send("""
                {"jsonrpc": "2.0", "method": "notifications/initialized"}""");
    }

    @AfterEach
    void killServer() throws InterruptedException {
        // 검증에 실패해도 이 테스트가 시작한 서버를 남기지 않는다.
        if (server != null && server.isAlive()) {
            server.destroyForcibly().waitFor();
        }
    }

    @Test
    void 도구_목록을_제공하고_호출에_응답하며_stdout에는_프로토콜만_출력한다() throws Exception {
        prepare();
        Path stderr = tempDir.resolve("stderr.log");

        startSession(stderr);
        try {
            JsonNode tools = call("tools/list", "{}").at("/result/tools");
            List<String> names = new ArrayList<>();
            tools.forEach(tool -> names.add(tool.get("name").asString()));
            assertThat(names).containsExactlyInAnyOrder("get_metadata", "list_children", "get_installed_programs",
                    "get_analysis_context", "find_related_paths", "submit_analysis_result", "submit_relationship",
                    "submit_group", "complete_grouping", "search_information");
            // 요청 ID, 묶음 ID, 허용 범위, 한도를 입력으로 받는 도구가 없어야 한다.
            tools.forEach(tool -> assertThat(tool.at("/inputSchema/properties").propertyNames())
                    .isSubsetOf("targetIds", "directoryId", "search", "infoType", "targetId", "programId", "page", "pageSize",
                            "proposals", "query", "submissionId", "decision", "purpose", "confirmedFacts", "inference",
                            "analysisScope", "evidenceIds", "relationshipType", "members", "reasoning", "reanalysisTargetIds",
                            "reviewedTargetIds", "ungroupedTargetIds", "groupIds"));

            // 정의하지 않은 입력으로 요청을 바꾸려는 호출은 도구를 실행하기 전에 거부된다.
            JsonNode injected = call("tools/call", "{\"name\": \"get_metadata\", \"arguments\": {\"targetIds\": ["
                    + target + "], \"requestId\": 999}}");
            assertThat(injected.at("/result/isError").asBoolean()).isTrue();

            JsonNode success = tool("get_metadata", "{\"targetIds\": [" + target + "]}");
            assertThat(success.at("/data/targets/0/targetId").asLong()).isEqualTo(target);
            assertThat(success.at("/data/targets/0/name").asString()).isEqualTo("root");
            JsonNode context = tool("get_analysis_context", "{\"infoType\": \"EVIDENCE\"}");
            assertThat(context.get("status").asString()).isEqualTo("SUCCESS");
            // API Key가 없어도 서버는 시작되고 외부 검색만 실패한다.
            JsonNode search = tool("search_information", "{\"query\": \"cache folder\"}");
            assertThat(search.at("/error/code").asString()).isEqualTo("SEARCH_NOT_CONFIGURED");
            JsonNode rejected = tool("list_children", "{\"directoryId\": " + target + "}");
            assertThat(rejected.at("/error/code").asString()).isEqualTo("BUDGET_EXCEEDED");
            assertThat(rejected.at("/error/retryable").asBoolean()).isFalse();

            // 조회 한도를 모두 사용한 뒤에도 확보한 근거로 제출할 수 있고, 묶음을 지정하는 입력은 받지 않는다.
            String submission = "{\"submissionId\": \"s1\", \"targetId\": " + target + ", \"decision\": \"ON_HOLD\","
                    + " \"purpose\": \"용도\", \"confirmedFacts\": \"사실\", \"inference\": \"추론\", \"analysisScope\": \"범위\","
                    + " \"evidenceIds\": [" + success.at("/data/targets/0/evidenceId") + "]";
            JsonNode injectedBatch = call("tools/call", "{\"name\": \"submit_analysis_result\", \"arguments\": "
                    + submission + ", \"batchId\": 999}}");
            assertThat(injectedBatch.at("/result/isError").asBoolean()).isTrue();
            assertThat(tool("submit_analysis_result", submission + "}").get("status").asString()).isEqualTo("SUCCESS");
            assertThat(tool("submit_analysis_result", submission + "}").at("/data/duplicate").asBoolean()).isTrue();
        } finally {
            closeInput();
        }

        assertThat(stdout).allSatisfy(line -> assertThat(JSON.readTree(line).get("jsonrpc").asString()).isEqualTo("2.0"));
        assertThat(Files.readString(stderr)).contains("get_metadata: ").doesNotContain(root.toString());
        assertThat(jdbc.queryForObject("SELECT used_value FROM request_budget WHERE scope_type = 'REQUEST'"
                + " AND budget_type = 'QUERY'", Long.class)).isEqualTo(3);
        assertThat(jdbc.queryForObject("SELECT used_value FROM request_budget WHERE budget_type = 'INVALID_SUBMISSION'"
                + " AND scope_id <> '*'", Long.class)).isEqualTo(1);
        // SDK가 형식 검사로 거부한 호출도 잘못된 입력으로 센다.
        assertThat(jdbc.queryForObject("SELECT used_value FROM request_budget WHERE budget_type = 'INVALID_INPUT'"
                + " AND scope_id <> '*'", Long.class)).isEqualTo(1);
    }

    @ParameterizedTest
    @CsvSource({"--pc-agent.mcp.batch-id=1,pc-agent.mcp.request-id", "--pc-agent.mcp.request-id=1,pc-agent.mcp.batch-id"})
    void 요청_ID나_묶음_ID를_전달하지_않으면_시작하지_않고_원인은_stderr에만_남긴다(String given, String missing) throws Exception {
        Path stderr = tempDir.resolve("stderr.log");

        start(stderr, "--pc-agent.database.path=" + tempDir.resolve("none.db"), given);

        assertThat(server.waitFor(60, TimeUnit.SECONDS)).isTrue();
        assertThat(server.exitValue()).isNotZero();
        assertThat(out.readLine()).isNull();
        assertThat(Files.readString(stderr)).contains(missing);
    }

    /** 클라이언트가 stdin을 닫으면 강제로 끝내지 않아도 서버가 스스로 종료되어야 한다. */
    @Test
    void stdin이_닫히면_스스로_정상_종료한다() throws Exception {
        prepare();
        startSession(tempDir.resolve("stderr.log"));
        assertThat(tool("get_metadata", "{\"targetIds\": [" + target + "]}").get("status").asString()).isEqualTo("SUCCESS");

        in.close();

        assertThat(server.waitFor(20, TimeUnit.SECONDS)).as("강제 종료 없이 끝남").isTrue();
        assertThat(server.exitValue()).isZero();
    }

    @Test
    void 강제_종료해도_커밋된_기록과_사용량이_남고_새_프로세스가_이어서_처리한다() throws Exception {
        prepare();
        startSession(tempDir.resolve("first.log"));
        JsonNode evidence = tool("get_metadata", "{\"targetIds\": [" + target + "]}").at("/data/targets/0/evidenceId");
        String submission = "{\"submissionId\": \"s1\", \"targetId\": " + target + ", \"decision\": \"ON_HOLD\","
                + " \"purpose\": \"용도\", \"confirmedFacts\": \"사실\", \"inference\": \"추론\", \"analysisScope\": \"범위\","
                + " \"evidenceIds\": [" + evidence + "]}";
        long id = tool("submit_analysis_result", submission).at("/data/id").asLong();

        server.destroyForcibly();

        assertThat(server.waitFor(20, TimeUnit.SECONDS)).isTrue();
        assertThat(server.exitValue()).as("정상 종료와 구분된다").isNotZero();

        startSession(tempDir.resolve("second.log"));
        JsonNode retry = tool("submit_analysis_result", submission);
        assertThat(retry.at("/data/id").asLong()).isEqualTo(id);
        assertThat(retry.at("/data/duplicate").asBoolean()).isTrue();
        tool("get_metadata", "{\"targetIds\": [" + target + "]}");
        closeInput();
        assertThat(jdbc.queryForObject("SELECT used_value FROM request_budget WHERE scope_type = 'REQUEST'"
                + " AND budget_type = 'QUERY'", Long.class)).as("이전 프로세스의 사용량에 이어서 센다").isEqualTo(2);
        assertThat(jdbc.queryForObject("PRAGMA integrity_check", String.class)).isEqualTo("ok");
    }

    /** 묶음이 바뀌면 남아 있는 이전 프로세스의 호출을 구분해 거부한다. */
    @Test
    void 다음_묶음이_시작되면_이전_프로세스의_호출을_거부한다() throws Exception {
        prepare();
        startSession(tempDir.resolve("stderr.log"));
        data.nextStage(request, "ANALYZING", "BATCH_ANALYSIS", target);

        JsonNode rejected = tool("get_metadata", "{\"targetIds\": [" + target + "]}");
        closeInput();

        assertThat(rejected.at("/error/code").asString()).isEqualTo("BATCH_CLOSED");
        assertThat(jdbc.queryForObject("SELECT sum(used_value) FROM request_budget", Long.class)).isZero();
    }

    private void start(Path stderr, String... args) throws IOException {
        List<String> command = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", System.getProperty("mcp.server.classpath"), "com.aiagent.mcpserver.McpServerApplication"));
        command.addAll(List.of(args));
        ProcessBuilder builder = new ProcessBuilder(command).redirectError(stderr.toFile());
        builder.environment().keySet().removeIf(name -> name.startsWith("PCAGENT_") || name.equals("TAVILY_API_KEY"));
        server = builder.start();
        in = server.outputWriter(StandardCharsets.UTF_8);
        out = server.inputReader(StandardCharsets.UTF_8);
    }

    /** stdin을 닫아 정상 종료시키고 남은 출력을 읽는다. */
    private void closeInput() throws Exception {
        in.close();
        assertThat(server.waitFor(20, TimeUnit.SECONDS)).as("강제 종료 없이 끝남").isTrue();
        for (String line = out.readLine(); line != null; line = out.readLine()) {
            stdout.add(line);
        }
    }

    private JsonNode tool(String name, String arguments) throws IOException {
        JsonNode response = call("tools/call", "{\"name\": \"" + name + "\", \"arguments\": " + arguments + "}");
        assertThat(response.at("/result/isError").asBoolean(false)).as(response.toString()).isFalse();
        return JSON.readTree(response.at("/result/content/0/text").asString());
    }

    private JsonNode call(String method, String params) throws IOException {
        int id = ++lastId;
        send("{\"jsonrpc\": \"2.0\", \"id\": " + id + ", \"method\": \"" + method + "\", \"params\": " + params + "}");
        while (true) {
            String line = out.readLine();
            assertThat(line).as("서버가 응답하지 않고 종료됨").isNotNull();
            stdout.add(line);
            JsonNode message = JSON.readTree(line);
            if (message.path("id").asInt(-1) == id) {
                return message;
            }
        }
    }

    private void send(String message) throws IOException {
        in.write(message.strip() + "\n");
        in.flush();
    }
}
