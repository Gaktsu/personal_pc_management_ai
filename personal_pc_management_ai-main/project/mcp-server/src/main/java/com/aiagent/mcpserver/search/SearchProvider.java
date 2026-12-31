package com.aiagent.mcpserver.search;

import java.util.List;

/** 외부 검색 서비스. 다른 서비스로 바꾸려면 이 인터페이스의 구현만 교체한다. 사용량 한도와 검색어 검사는 호출하는 쪽이 담당한다. */
public interface SearchProvider {

    /** 사용량을 구분하는 서비스 이름. 저장된 사용량과 연결되므로 바꾸지 않는다. */
    String name();

    /** 검색 한 번에 사용하는 크레딧 */
    int creditsPerSearch();

    /** 매월 무료로 제공되는 크레딧. 설정으로 이보다 큰 한도를 지정해도 이 값까지만 사용한다. */
    int freeCreditsPerMonth();

    /** API Key 등 검색에 필요한 설정이 있으면 true */
    boolean isConfigured();

    /**
     * 검색을 한 번 수행한다. 실패해도 크레딧이 사용되었을 수 있으므로 구현은 자동으로 다시 시도하지 않는다.
     *
     * @param query 외부로 보내도 되는지 검사를 마친 검색어
     * @param maxResults 최대 결과 수
     * @param check 응답을 기다리는 동안 반복해서 실행하는 검사. 예외를 던지면 통신을 중단하고 그 예외를 전달한다
     * @return 검색 결과. 없으면 빈 목록
     * @throws SearchException 검색하지 못한 경우. 메시지에 API Key나 응답 내용을 넣지 않는다
     */
    List<SearchResult> search(String query, int maxResults, Runnable check);
}
