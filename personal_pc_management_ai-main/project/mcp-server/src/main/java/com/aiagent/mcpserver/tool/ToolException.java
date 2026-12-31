package com.aiagent.mcpserver.tool;

/** 도구 호출이나 항목 하나를 거부할 때 발생한다. 메시지는 에이전트에 그대로 전달된다. */
class ToolException extends RuntimeException {

    private final ToolErrorCode code;

    ToolException(ToolErrorCode code, String message) {
        super(message);
        this.code = code;
    }

    ToolError toError() {
        return ToolError.of(code, getMessage());
    }
}
