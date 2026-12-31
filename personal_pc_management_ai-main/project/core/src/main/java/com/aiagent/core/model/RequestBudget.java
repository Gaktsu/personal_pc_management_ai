package com.aiagent.core.model;

/**
 * request_budget 행
 *
 * @param scopeId 요청 ID, 단계 이름({@link BatchStage}), 묶음 ID, 대상 ID 중 하나. {@link #EACH}이면 한도를 따로 정하지 않은
 *        묶음이나 대상마다 처음 사용할 때 적용하는 기본 한도이며, 이 행의 사용량은 늘어나지 않는다
 */
public record RequestBudget(
        long requestId,
        String budgetType,
        long limitValue,
        long usedValue,
        BudgetScope scopeType,
        String scopeId) {

    public static final String EACH = "*";

    /** 조회 도구의 호출 횟수. 요청, 단계, 묶음, 대상마다 한도가 있다 */
    public static final String QUERY = "QUERY";
    /** 제출 도구의 호출 횟수. 조회 한도와 따로 센다 */
    public static final String SUBMIT = "SUBMIT";
    /** 묶음 하나에서 잘못된 입력으로 거부된 조회 도구의 호출 횟수 */
    public static final String INVALID_INPUT = "INVALID_INPUT";
    /** 묶음 하나에서 잘못된 내용으로 거부된 제출 도구의 호출 횟수. 조회에서 잘못한 횟수가 제출을 막지 않도록 따로 센다 */
    public static final String INVALID_SUBMISSION = "INVALID_SUBMISSION";
    /** 묶음 하나에서 개인정보나 허용 검색어 정책으로 거부한 외부 검색의 횟수. 모두 사용하면 외부 검색만 차단한다 */
    public static final String REJECTED_SEARCH = "REJECTED_SEARCH";
    /** 요청 전체에서 초기 범위 밖의 관련 경로를 새로 조사한 횟수 */
    public static final String EXPANSION = "EXPANSION";
}
