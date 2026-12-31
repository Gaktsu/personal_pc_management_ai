package com.aiagent.mcpserver.repository;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import com.aiagent.core.testing.TestData;
import com.aiagent.core.testing.TestDatabase;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.jdbc.core.JdbcTemplate;

/** 서로 다른 프로세스가 같은 DB에서 외부 검색 사용량을 예약해도 한도를 지키고, 프로세스를 다시 실행해도 사용량이 이어지는지 확인한다. */
@Timeout(value = 120, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class ExternalSearchUsageProcessTest {

    private static final int PROCESSES = 3;
    private static final int ATTEMPTS = 20;

    @TempDir
    Path tempDir;

    private final List<Process> started = new ArrayList<>();
    private Path db;
    private JdbcTemplate jdbc;
    private long request;

    @BeforeEach
    void createDatabase() {
        db = tempDir.resolve("usage.db");
        jdbc = new JdbcTemplate(TestDatabase.create(db));
        request = new TestData(jdbc).request();
    }

    @AfterEach
    void killProcesses() throws InterruptedException {
        for (Process process : started) {
            if (process.isAlive()) {
                process.destroyForcibly().waitFor();
            }
        }
    }

    /** 검색 한 번에 2크레딧을 사용한다. 일일 한도와 월간 한도에 먼저 이르는 경우를 각각 확인한다. */
    @ParameterizedTest
    @CsvSource({"25,1000,25", "1000,41,20"})
    void 여러_프로세스가_동시에_예약해도_한도를_넘지_않고_재실행해도_이어진다(long daily, long monthly, int expected) throws Exception {
        int reserved = 0;
        for (int count : reserveTogether(PROCESSES, daily, monthly)) {
            reserved += count;
        }

        assertThat(reserved).isEqualTo(expected);
        assertThat(used("DAY")).isEqualTo(expected);
        assertThat(used("MONTH")).isEqualTo(expected * 2L);

        assertThat(reserveTogether(1, daily, monthly)).as("새로 실행한 프로세스").containsExactly(0);
        assertThat(used("DAY")).isEqualTo(expected);
        assertThat(used("MONTH")).isEqualTo(expected * 2L);
    }

    /** 모든 프로세스가 준비된 뒤 동시에 시작하고, 프로세스마다 예약한 횟수를 반환한다. */
    private List<Integer> reserveTogether(int count, long daily, long monthly) throws Exception {
        List<Process> processes = new ArrayList<>();
        List<BufferedReader> outputs = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            Process process = start(daily, monthly);
            processes.add(process);
            outputs.add(process.inputReader());
        }
        for (int i = 0; i < count; i++) {
            readUntil(processes.get(i), outputs.get(i), "READY");
        }
        for (Process process : processes) {
            process.getOutputStream().write('\n');
            process.getOutputStream().flush();
        }
        List<Integer> reserved = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            reserved.add(Integer.parseInt(readUntil(processes.get(i), outputs.get(i), "RESERVED ").substring("RESERVED ".length())));
            assertThat(processes.get(i).waitFor(30, TimeUnit.SECONDS)).isTrue();
            assertThat(processes.get(i).exitValue()).isZero();
        }
        return reserved;
    }

    private Process start(long daily, long monthly) throws IOException {
        ProcessBuilder builder = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                SearchReservationProcess.class.getName(), db.toString(), Long.toString(request), Integer.toString(ATTEMPTS),
                Long.toString(daily), Long.toString(monthly))
                .redirectError(tempDir.resolve("process" + started.size() + ".log").toFile());
        // 명령줄 길이 제한을 피하려고 classpath는 환경 변수로 전달한다.
        builder.environment().put("CLASSPATH", System.getProperty("java.class.path"));
        builder.environment().keySet().removeIf(name -> name.startsWith("PCAGENT_") || name.equals("TAVILY_API_KEY"));
        Process process = builder.start();
        started.add(process);
        return process;
    }

    private String readUntil(Process process, BufferedReader output, String prefix) throws IOException {
        for (String line = output.readLine(); line != null; line = output.readLine()) {
            if (line.startsWith(prefix)) {
                return line;
            }
        }
        throw new AssertionError(prefix + "을(를) 출력하지 않고 종료됨: "
                + Files.readString(tempDir.resolve("process" + started.indexOf(process) + ".log")));
    }

    private long used(String type) {
        return jdbc.queryForObject("SELECT sum(used_value) FROM external_search_usage WHERE period_type = ?", Long.class, type);
    }
}
