package com.aiagent.core.program;

/** 레지스트리를 읽지 못했을 때 발생한다. 기록에 남으므로 경로나 프로그램 이름은 담지 않는다. */
public class RegistryReadException extends Exception {

    /** 레지스트리 키가 없음을 나타내는 코드 */
    public static final String NOT_FOUND = "WIN32_2";

    private final String code;

    /** @param code 실패 원인 코드. 예: WIN32_5(접근 거부) */
    public RegistryReadException(String code) {
        super("레지스트리를 읽지 못했습니다: " + code);
        this.code = code;
    }

    public String code() {
        return code;
    }
}
