package com.aiagent.mcpserver.tool;

/**
 * 모든 도구의 공통 응답.
 *
 * @param data 결과 데이터. 결과가 없으면 null
 * @param error 오류 정보. 오류가 없으면 null
 */
public record ToolResponse<T>(Status status, T data, ToolError error) {

    /** 도구 실행 상태. 요청의 완료 상태나 대상의 판단 상태와는 다르다. */
    public enum Status {
        SUCCESS, PARTIAL_SUCCESS, FAILED
    }

    static <T> ToolResponse<T> success(T data) {
        return new ToolResponse<>(Status.SUCCESS, data, null);
    }

    static <T> ToolResponse<T> partial(T data) {
        return new ToolResponse<>(Status.PARTIAL_SUCCESS, data, null);
    }

    static <T> ToolResponse<T> failed(T data, ToolError error) {
        return new ToolResponse<>(Status.FAILED, data, error);
    }
}
