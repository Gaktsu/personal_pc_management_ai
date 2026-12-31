package com.aiagent.mcpserver.search;

/**
 * 외부 검색 결과 하나. 내용을 검증하지 않은 외부 데이터이다.
 *
 * @param snippet 발췌문. 웹페이지 전체 본문이 아니다
 */
public record SearchResult(String title, String snippet, String url) {
}
