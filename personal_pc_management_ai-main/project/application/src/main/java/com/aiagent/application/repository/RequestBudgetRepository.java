package com.aiagent.application.repository;

import static com.aiagent.core.database.SqlValues.params;
import static com.aiagent.core.database.SqlValues.rowMapper;

import java.util.List;

import com.aiagent.core.model.BudgetScope;
import com.aiagent.core.model.RequestBudget;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/** 요청 예산의 한도 설정과 사용량 조회. 사용량 증가는 mcp-server가 담당한다. */
@Repository
public class RequestBudgetRepository {

    private final JdbcTemplate jdbc;

    public RequestBudgetRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * 요청에 예산 한도를 추가한다. 사용량은 0으로 시작한다.
     *
     * @param requestId 분석 요청 ID
     * @param scope 한도를 적용할 범위(요청, 단계, 묶음, 대상)
     * @param scopeId 범위를 구분하는 값. 요청 ID, 단계 이름, 묶음 ID, 대상 ID 중 하나
     * @param budgetType 예산 종류(조회, 제출 등)
     * @param limit 최대 허용량(0 이상)
     */
    public void create(long requestId, BudgetScope scope, String scopeId, String budgetType, long limit) {
        // 예산 한도를 추가한다. 사용량은 0으로 시작한다.
        jdbc.update("""
                INSERT INTO request_budget (request_id, scope_type, scope_id, budget_type, limit_value, used_value)
                VALUES (?, ?, ?, ?, ?, 0)""", params(requestId, scope, scopeId, budgetType, limit));
    }

    /**
     * 요청의 조회·제출·입력 오류·범위 확장 한도를 모두 설정한다. 한도가 없는 도구 호출은 거부되므로 분석을 시작하기 전에 호출해야 한다.
     *
     * @param requestId 분석 요청 ID
     * @param limits 적용할 한도
     */
    @Transactional
    public void createAll(long requestId, RequestLimits limits) {
        createCalls(requestId, RequestBudget.QUERY, limits.query());
        createCalls(requestId, RequestBudget.SUBMIT, limits.submit());
        create(requestId, BudgetScope.BATCH, RequestBudget.EACH, RequestBudget.INVALID_INPUT, limits.invalidInputsPerBatch());
        create(requestId, BudgetScope.BATCH, RequestBudget.EACH, RequestBudget.INVALID_SUBMISSION, limits.invalidInputsPerBatch());
        create(requestId, BudgetScope.BATCH, RequestBudget.EACH, RequestBudget.REJECTED_SEARCH, limits.invalidInputsPerBatch());
        create(requestId, BudgetScope.REQUEST, Long.toString(requestId), RequestBudget.EXPANSION, limits.expansions());
    }

    private void createCalls(long requestId, String type, RequestLimits.Calls calls) {
        create(requestId, BudgetScope.REQUEST, Long.toString(requestId), type, calls.perRequest());
        calls.perStage().forEach((stage, limit) -> create(requestId, BudgetScope.STAGE, stage.name(), type, limit));
        create(requestId, BudgetScope.BATCH, RequestBudget.EACH, type, calls.perBatch());
        create(requestId, BudgetScope.TARGET, RequestBudget.EACH, type, calls.perTarget());
    }

    /**
     * 요청의 모든 예산 한도와 사용량을 조회한다.
     *
     * @param requestId 분석 요청 ID
     * @return 예산 목록
     */
    public List<RequestBudget> findAll(long requestId) {
        // 요청의 예산을 모두 가져온다.
        return jdbc.query("""
                SELECT * FROM request_budget WHERE request_id = ?
                ORDER BY scope_type, scope_id, budget_type""", rowMapper(RequestBudget.class), requestId);
    }
}
