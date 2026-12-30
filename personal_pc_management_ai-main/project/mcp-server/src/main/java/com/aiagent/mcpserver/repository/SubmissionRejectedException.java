package com.aiagent.mcpserver.repository;

/** 요청 종료·취소, 제출 ID 충돌 또는 한도 초과로 기록을 거부했을 때 발생한다. */
public class SubmissionRejectedException extends RuntimeException {

    public enum Reason {
        REQUEST_CLOSED, SUBMISSION_ID_CONFLICT, BUDGET_EXCEEDED
    }

    private final Reason reason;

    public SubmissionRejectedException(Reason reason, String message) {
        super(message);
        this.reason = reason;
    }

    /**
     * 거부된 이유를 반환한다.
     *
     * @return 요청 종료, 제출 ID 충돌, 예산 초과 중 하나
     */
    public Reason reason() {
        return reason;
    }
}
