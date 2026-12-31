package com.aiagent.mcpserver.tool;

/** 도구가 반환하는 오류의 종류. 에이전트가 다음 행동을 정할 수 있도록 다시 시도할 만한 오류인지 함께 알린다. */
public enum ToolErrorCode {
    /** 실행 설정의 요청이 DB에 없음 */
    REQUEST_NOT_FOUND(false),
    /** 초기 수집이 끝나지 않았거나 실행 중인 묶음이 없는 요청 */
    REQUEST_NOT_READY(false),
    /** 종료되었거나 취소된 요청 */
    REQUEST_CLOSED(false),
    /** 이 세션에 배정된 묶음이 끝났거나 단계가 바뀜. 이 세션에서는 더 진행할 수 없다 */
    BATCH_CLOSED(false),
    /** 현재 단계에서 사용할 수 없는 기능 */
    STAGE_NOT_ALLOWED(false),
    /** 요청, 단계, 묶음 중 하나의 호출 한도나 범위 확장 한도를 모두 사용함 */
    BUDGET_EXCEEDED(false),
    /** 이 대상의 호출 한도를 모두 사용함. 다른 대상은 계속 진행할 수 있다 */
    TARGET_BUDGET_EXCEEDED(false),
    /** 이번 묶음에서 잘못된 입력을 너무 많이 전달해 조회나 제출 도구를 차단함 */
    INVALID_INPUT_LIMIT(false),
    /** 도구 하나의 실행 시간 제한을 넘어 조회하지 않은 항목 */
    TIME_LIMIT_EXCEEDED(true),
    INVALID_INPUT(false),
    /** 이미 처리한 제출 ID로 다른 내용을 보냄. 새 내용은 새 제출 ID로 보내야 한다 */
    SUBMISSION_CONFLICT(false),
    /** 이번 요청에 허용되지 않은 ID. 존재하지 않는 ID와 구분하지 않는다 */
    NOT_ALLOWED(false),
    /** 대상, 프로그램, 제안한 경로의 관련성을 확인할 근거가 없음 */
    INSUFFICIENT_EVIDENCE(false),
    /** 수집한 뒤 바뀌었거나 이번 요청에서 다시 확인하지 못한 근거. 다시 조회해 새 근거(T-)를 사용해야 한다 */
    EVIDENCE_OUTDATED(false),
    /** 이번 요청의 분석 범위를 벗어났거나 확장이 허용되지 않는 경로 */
    OUT_OF_SCOPE(false),
    /** 시스템 보호 대상 */
    PROTECTED(false),
    /** 수집한 뒤 사라졌거나 링크 등 다른 항목으로 바뀐 경로 */
    PATH_CHANGED(false),
    /** 제안한 경로가 없음 */
    NOT_FOUND(false),
    /** 접근 거부 등으로 조회하지 못함. 경로가 없다는 뜻이 아니다 */
    ACCESS_FAILED(false),
    /** 전달한 대상을 하나도 조회하지 못함. 이유는 항목별 오류에 있다 */
    ALL_FAILED(false),
    /** 경로나 개인정보가 있거나 안전한지 확인하지 못한 외부 검색어 */
    UNSAFE_QUERY(false),
    /** 이번 묶음에서 허용되지 않는 검색어가 반복되어 외부 검색만 차단함. 다른 도구는 계속 사용할 수 있다 */
    REJECTED_SEARCH_LIMIT(false),
    /** 외부 검색 API Key가 설정되지 않음 */
    SEARCH_NOT_CONFIGURED(false),
    /** 외부 검색의 일일 또는 월간 한도를 모두 사용함 */
    SEARCH_LIMIT_EXCEEDED(false),
    /** 외부 검색 서비스가 인증 실패 등으로 거부함 */
    SEARCH_REJECTED(false),
    /** 외부 검색 서비스의 네트워크 또는 서버 오류. 다시 시도하면 검색 한도를 또 사용한다 */
    SEARCH_UNAVAILABLE(true),
    /** DB 잠금 등 일시적인 오류 */
    TEMPORARY_ERROR(true),
    INTERNAL_ERROR(false);

    private final boolean retryable;

    ToolErrorCode(boolean retryable) {
        this.retryable = retryable;
    }

    public boolean retryable() {
        return retryable;
    }

    /**
     * 에이전트가 전달한 값이 잘못되어 발생했으면 true. 같은 값으로는 반복해도 해결되지 않는다.
     * 허용되지 않는 검색어(UNSAFE_QUERY)는 다른 도구를 막지 않도록 외부 검색 도구가 따로 센다.
     */
    boolean isInvalidInput() {
        return this == INVALID_INPUT || this == SUBMISSION_CONFLICT || this == STAGE_NOT_ALLOWED
                || this == NOT_ALLOWED || this == INSUFFICIENT_EVIDENCE || this == EVIDENCE_OUTDATED
                || this == OUT_OF_SCOPE || this == PROTECTED;
    }
}
