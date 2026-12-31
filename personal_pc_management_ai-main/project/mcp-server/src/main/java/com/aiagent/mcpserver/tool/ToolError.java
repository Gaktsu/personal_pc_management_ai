package com.aiagent.mcpserver.tool;

/** 오류 정보. message에는 실제 경로나 내부 오류 내용을 넣지 않는다. */
public record ToolError(ToolErrorCode code, String message, boolean retryable) {

    public static ToolError of(ToolErrorCode code, String message) {
        return new ToolError(code, message, code.retryable());
    }
}
