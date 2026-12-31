package com.aiagent.mcpserver.repository;

import java.io.IOException;
import java.sql.SQLException;
import java.time.Instant;

import com.aiagent.mcpserver.McpServerApplication;

import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;

/**
 * 별도 프로세스에서 외부 검색 사용량을 예약하는 테스트용 프로그램. 외부 서비스에는 접속하지 않는다.
 * 준비되면 READY를, 한 줄을 입력받은 뒤 예약을 마치면 RESERVED와 성공한 횟수를 출력한다.
 */
final class SearchReservationProcess {

    private static final int SQLITE_BUSY = 5;

    private SearchReservationProcess() {
    }

    /** @param args DB 경로, 요청 ID, 시도 횟수, 일일 한도, 월간 한도 */
    public static void main(String[] args) throws IOException {
        // MCP 서버가 stdin의 시작 신호를 먼저 읽지 않도록 끈다.
        try (var context = new SpringApplicationBuilder(McpServerApplication.class).web(WebApplicationType.NONE).run(
                "--pc-agent.database.path=" + args[0], "--spring.ai.mcp.server.enabled=false")) {
            SubmissionRecorder recorder = context.getBean(SubmissionRecorder.class);
            ExternalSearchUsageRepository usage = context.getBean(ExternalSearchUsageRepository.class);
            System.out.println("READY");
            System.out.flush();
            System.in.read();
            int reserved = 0;
            for (int i = 0; i < Integer.parseInt(args[2]);) {
                try {
                    recorder.writeWhileOpen(Long.parseLong(args[1]), () -> {
                        if (usage.reserve("FAKE", Instant.parse("2026-12-30T10:00:00Z"), 2, Long.parseLong(args[3]),
                                Long.parseLong(args[4])).isPresent()) {
                            throw new LimitExceeded();
                        }
                        return null;
                    });
                    reserved++;
                    i++;
                } catch (LimitExceeded e) {
                    // 한도를 넘은 예약은 취소되며 횟수에 넣지 않는다.
                    i++;
                } catch (RuntimeException e) {
                    // 다른 프로세스가 DB를 오래 잠그면 예약하지 못한 채 취소된다. 서버의 TEMPORARY_ERROR처럼 다시 시도한다.
                    if (!isBusy(e)) {
                        throw e;
                    }
                }
            }
            System.out.println("RESERVED " + reserved);
            System.out.flush();
        }
    }

    private static boolean isBusy(Throwable e) {
        for (Throwable cause = e; cause != null; cause = cause.getCause()) {
            if (cause instanceof SQLException sql && sql.getErrorCode() == SQLITE_BUSY) {
                return true;
            }
        }
        return false;
    }

    private static final class LimitExceeded extends RuntimeException {
    }
}
