package com.aiagent.mcpserver.search;

import java.util.Optional;

/**
 * 외부 검색 API Key를 읽는 곳. 지금은 이 PC 사용자의 환경 변수에서 읽는다. 사용자별 설정 화면이나 Windows 자격 증명 관리자를
 * 사용하려면 이 인터페이스의 구현만 바꾼다. 호출할 때마다 읽으므로 값을 보관하거나 기록하지 않는다.
 */
@FunctionalInterface
public interface SearchApiKey {

    /** @return API Key. 설정하지 않았으면 빈 값 */
    Optional<String> find();
}
