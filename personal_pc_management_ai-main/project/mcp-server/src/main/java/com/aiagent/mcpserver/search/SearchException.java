package com.aiagent.mcpserver.search;

/** 외부 검색에 실패했을 때 발생한다. 원인 예외에는 요청 정보가 있을 수 있으므로 연결하지 않는다. */
public class SearchException extends RuntimeException {

    public enum Reason {
        /** API Key가 없거나 형식이 잘못됨 */
        NOT_CONFIGURED,
        /** 서비스가 사용량 한도 초과로 거부함 */
        LIMIT_EXCEEDED,
        /** 인증 실패 등 다시 시도해도 해결되지 않는 거부 */
        REJECTED,
        /** 네트워크 오류, 서버 오류, 일시적인 호출 제한 */
        UNAVAILABLE,
        TIMEOUT
    }

    private final Reason reason;

    public SearchException(Reason reason, String message) {
        super(message);
        this.reason = reason;
    }

    public Reason reason() {
        return reason;
    }
}
