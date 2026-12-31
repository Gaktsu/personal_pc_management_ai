package com.aiagent.mcpserver.tool;

import java.util.List;

/** 검증한 페이지 입력. 다음 페이지가 있는지 알 수 있도록 한 건을 더 조회한다. */
record PageRequest(int page, int size) {

    static final int DEFAULT_SIZE = 20;
    static final int MAX_SIZE = 50;
    private static final int MAX_PAGE = 1_000_000;

    /** 응답의 페이지 정보 */
    public record PageInfo(int page, int pageSize, boolean hasNext) {
    }

    /**
     * @param page 1부터 시작하는 페이지 번호. null이면 첫 페이지
     * @param size 페이지 크기. null이면 기본값
     */
    static PageRequest of(Integer page, Integer size) {
        int number = page == null ? 1 : page;
        int count = size == null ? DEFAULT_SIZE : size;
        if (number < 1 || number > MAX_PAGE || count < 1 || count > MAX_SIZE) {
            throw new ToolException(ToolErrorCode.INVALID_INPUT,
                    "page는 1 이상 " + MAX_PAGE + " 이하, pageSize는 1 이상 " + MAX_SIZE + " 이하여야 합니다.");
        }
        return new PageRequest(number, count);
    }

    int limit() {
        return size + 1;
    }

    int offset() {
        return (page - 1) * size;
    }

    <T> List<T> trim(List<T> found) {
        return found.size() > size ? found.subList(0, size) : found;
    }

    PageInfo info(List<?> found) {
        return new PageInfo(page, size, found.size() > size);
    }
}
