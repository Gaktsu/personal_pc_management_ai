package com.aiagent.mcpserver.repository;

import static com.aiagent.core.database.SqlValues.rowMapper;

import java.util.List;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

import com.aiagent.core.repository.RequestAccessException;
import com.aiagent.core.repository.RequestRepository;
import com.aiagent.mcpserver.repository.SubmissionRejectedException.Reason;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/** 요청 상태 검사, 데이터 기록, 제출 영수증을 하나의 쓰기 트랜잭션으로 처리한다. */
@Repository
public class SubmissionRecorder {

    /** resultId는 기록된 행의 ID, duplicate는 이미 처리된 제출의 재시도였는지 여부 */
    public record Outcome(long resultId, boolean duplicate) {
    }

    private record Receipt(String toolType, String payloadHash, String resultRef) {
    }

    private final JdbcTemplate jdbc;
    private final RequestRepository requests;

    public SubmissionRecorder(JdbcTemplate jdbc, RequestRepository requests) {
        this.jdbc = jdbc;
        this.requests = requests;
    }

    /**
     * 제출을 기록하고 영수증을 남긴다. 같은 ID와 내용의 재시도는 다시 기록하지 않고 기존 결과 ID를 반환한다.
     *
     * @param requestId 분석 요청 ID
     * @param submissionId 제출을 구분하는 ID. 재시도할 때는 같은 값을 사용한다
     * @param toolType 제출 도구 이름(예: submit_group)
     * @param payloadHash 제출 내용의 지문. 같은 ID로 다른 내용이 왔는지 확인할 때 사용한다
     * @param write 임시 데이터를 기록하고 ID를 반환하는 작업
     * @return 결과 ID와 재시도 여부
     * @throws SubmissionRejectedException 요청이 종료·취소되었거나 같은 제출 ID로 다른 내용을 보낸 경우
     * @throws RequestAccessException 없는 요청인 경우
     */
    @Transactional
    public Outcome submit(long requestId, String submissionId, String toolType, String payloadHash, LongSupplier write) {
        lock(requestId);
        // 같은 제출 ID로 이미 처리한 영수증이 있는지 찾는다.
        List<Receipt> receipts = jdbc.query(
                "SELECT tool_type, payload_hash, result_ref FROM submission_receipt WHERE request_id = ? AND submission_id = ?",
                rowMapper(Receipt.class), requestId, submissionId);
        if (!receipts.isEmpty()) {
            Receipt receipt = receipts.getFirst();
            if (!receipt.toolType().equals(toolType) || !receipt.payloadHash().equals(payloadHash)) {
                throw new SubmissionRejectedException(Reason.SUBMISSION_ID_CONFLICT,
                        "같은 제출 ID로 다른 내용이 이미 제출되었습니다: " + submissionId);
            }
            return new Outcome(Long.parseLong(receipt.resultRef()), true);
        }
        requireOpen(requestId);
        long resultId = write.getAsLong();
        // 제출 영수증을 남긴다. 나중에 같은 제출이 다시 오면 이 기록으로 구분한다.
        jdbc.update("""
                INSERT INTO submission_receipt (request_id, submission_id, tool_type, payload_hash, result_ref)
                VALUES (?, ?, ?, ?, ?)""", requestId, submissionId, toolType, payloadHash, Long.toString(resultId));
        return new Outcome(resultId, false);
    }

    /**
     * 추가 조사로 수집한 대상, 관찰값, 근거처럼 영수증이 필요 없는 기록을 요청이 열려 있을 때만 수행한다.
     *
     * @param requestId 분석 요청 ID
     * @param write 수행할 기록 작업
     * @return 기록 작업의 반환값
     * @throws SubmissionRejectedException 요청이 종료되었거나 취소 요청된 경우
     * @throws RequestAccessException 없는 요청인 경우
     */
    @Transactional
    public <T> T writeWhileOpen(long requestId, Supplier<T> write) {
        lock(requestId);
        requireOpen(requestId);
        return write.get();
    }

    /**
     * 값을 바꾸지 않는 UPDATE로 쓰기 잠금을 먼저 얻는다.
     * SQLite에는 SELECT FOR UPDATE가 없고, 읽기로 시작한 트랜잭션은 상태 확인 후 쓰기로 전환할 때 busy_timeout을
     * 기다리지 못하고 실패할 수 있다. 잠금을 얻은 뒤에는 application이 취소나 종료를 커밋할 수 없으므로 상태 검사와
     * 기록 사이에 끼어들 틈이 없다.
     *
     * @param requestId 분석 요청 ID
     * @throws RequestAccessException 없는 요청인 경우
     */
    private void lock(long requestId) {
        // 상태에 같은 값을 다시 넣는다. 값은 바뀌지 않지만 쓰기 작업이므로 쓰기 잠금을 얻는다.
        if (jdbc.update("UPDATE analysis_request SET status = status WHERE id = ?", requestId) == 0) {
            throw new RequestAccessException("존재하지 않는 요청입니다: " + requestId);
        }
    }

    /**
     * 요청이 새 기록을 받을 수 있는 상태인지 검사한다.
     *
     * @param requestId 분석 요청 ID
     * @throws SubmissionRejectedException 종료되었거나 취소 요청된 경우
     */
    private void requireOpen(long requestId) {
        if (!requests.findById(requestId).orElseThrow().isOpen()) {
            throw new SubmissionRejectedException(Reason.REQUEST_CLOSED,
                    "종료되었거나 취소 요청된 요청에는 기록할 수 없습니다: " + requestId);
        }
    }
}
