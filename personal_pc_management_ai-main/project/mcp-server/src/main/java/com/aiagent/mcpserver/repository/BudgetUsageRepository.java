package com.aiagent.mcpserver.repository;

import static com.aiagent.core.database.SqlValues.params;
import static com.aiagent.core.database.SqlValues.rowMapper;

import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import com.aiagent.core.model.AnalysisBatch;
import com.aiagent.core.model.BudgetScope;
import com.aiagent.core.model.RequestBudget;
import com.aiagent.mcpserver.repository.SubmissionRejectedException.Reason;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/** 요청 예산의 사용량 증가. 한도 자체는 변경할 수 없다. */
@Repository
public class BudgetUsageRepository {

    public record Scope(BudgetScope type, String id) {
    }

    private final JdbcTemplate jdbc;

    public BudgetUsageRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * 도구 호출 한 번을 요청 전체, 현재 단계, 현재 묶음의 예산에서 함께 차감하고, 대상별 예산도 차감한다.
     *
     * <p>대상의 예산이 모자라면 그 대상만 차감하지 않는다. 다른 대상의 분석은 계속할 수 있어야 하고, 거부된 호출도 요청의
     * 횟수에는 포함해야 반복을 막을 수 있기 때문이다.
     *
     * @param requestId 분석 요청 ID
     * @param budgetType 조회({@link RequestBudget#QUERY}) 또는 제출({@link RequestBudget#SUBMIT})
     * @param targetIds 호출에 전달된 대상 ID. 요청에 허용되지 않은 ID는 차감하지 않고 무시한다
     * @return 예산을 모두 사용한 대상 ID
     * @throws SubmissionRejectedException 실행 중인 묶음이 없거나, 대상을 뺀 범위 중 하나라도 한도를 초과한 경우
     */
    @Transactional
    public Set<Long> consumeCall(long requestId, String budgetType, Collection<Long> targetIds) {
        AnalysisBatch batch = requireRunningBatch(requestId);
        consume(requestId, budgetType, 1, callScopes(requestId, batch));
        Set<Long> exhausted = new HashSet<>();
        for (long targetId : targetIds) {
            boolean allowed = jdbc.queryForObject(
                    "SELECT count(*) FROM request_target WHERE request_id = ? AND target_id = ?", Integer.class,
                    requestId, targetId) > 0;
            if (allowed && !tryConsume(requestId, budgetType, 1, new Scope(BudgetScope.TARGET, Long.toString(targetId)))) {
                exhausted.add(targetId);
            }
        }
        return exhausted;
    }

    /**
     * 현재 묶음에서 잘못된 입력을 한 번 사용한 것으로 기록한다. 이미 한도에 이르렀으면 그대로 둔다.
     *
     * @param requestId 분석 요청 ID
     * @param budgetType 조회({@link RequestBudget#INVALID_INPUT}), 제출({@link RequestBudget#INVALID_SUBMISSION}),
     *        외부 검색({@link RequestBudget#REJECTED_SEARCH}) 중 하나
     * @throws SubmissionRejectedException 실행 중인 묶음이 없는 경우
     */
    @Transactional
    public void recordInvalidInput(long requestId, String budgetType) {
        tryConsume(requestId, budgetType, 1, batchScope(requireRunningBatch(requestId)));
    }

    /**
     * 현재 묶음에서 잘못된 입력의 한도를 모두 사용했는지 확인한다. 한도가 설정되지 않았으면 모두 사용한 것으로 본다.
     *
     * @param requestId 분석 요청 ID
     * @param budgetType 조회({@link RequestBudget#INVALID_INPUT}), 제출({@link RequestBudget#INVALID_SUBMISSION}),
     *        외부 검색({@link RequestBudget#REJECTED_SEARCH}) 중 하나
     * @return 모두 사용했으면 true
     * @throws SubmissionRejectedException 실행 중인 묶음이 없는 경우
     */
    @Transactional
    public boolean isInvalidInputExhausted(long requestId, String budgetType) {
        return remaining(requestId, budgetType, batchScope(requireRunningBatch(requestId))) <= 0;
    }

    /**
     * 요청 전체, 단계, 묶음에 남은 도구 호출 횟수를 구한다.
     *
     * @return 세 범위 중 가장 적게 남은 횟수. 한도가 없는 범위가 있으면 0이다
     */
    public long remainingCalls(long requestId, String budgetType, AnalysisBatch batch) {
        return callScopes(requestId, batch).stream().mapToLong(scope -> remaining(requestId, budgetType, scope)).min()
                .orElseThrow();
    }

    /** 묶음에 남은 호출 횟수 */
    public long remainingInBatch(long requestId, String budgetType, AnalysisBatch batch) {
        return remaining(requestId, budgetType, batchScope(batch));
    }

    /** 요청과 단계에 남은 호출 횟수 중 적은 것 */
    public long remainingInStage(long requestId, String budgetType, AnalysisBatch batch) {
        return callScopes(requestId, batch).stream().filter(scope -> scope.type() != BudgetScope.BATCH)
                .mapToLong(scope -> remaining(requestId, budgetType, scope)).min().orElseThrow();
    }

    /**
     * 범위 하나에 남은 예산을 구한다. 아직 사용하지 않은 묶음과 대상은 기본 한도로 계산한다.
     *
     * @return 남은 양. 한도가 없으면 0
     */
    private long remaining(long requestId, String budgetType, Scope scope) {
        // 범위의 한도가 있으면 그 행을, 없으면 기본 한도(*)를 사용한다. 기본 한도는 뒤에 정렬한다.
        return jdbc.queryForList("""
                SELECT limit_value - used_value FROM request_budget
                WHERE request_id = ?1 AND scope_type = ?2 AND scope_id IN (?3, ?4) AND budget_type = ?5
                ORDER BY scope_id = ?4 LIMIT 1""", Long.class,
                params(requestId, scope.type(), scope.id(), RequestBudget.EACH, budgetType)).stream().findFirst().orElse(0L);
    }

    private static List<Scope> callScopes(long requestId, AnalysisBatch batch) {
        return List.of(new Scope(BudgetScope.REQUEST, Long.toString(requestId)),
                new Scope(BudgetScope.STAGE, batch.stage().name()), batchScope(batch));
    }

    /**
     * 관련된 모든 범위의 예산 사용량을 함께 증가시킨다. 하나라도 한도를 넘거나 한도가 없으면 전부 취소된다.
     *
     * @param requestId 분석 요청 ID
     * @param budgetType 예산 종류(조회, 제출 등)
     * @param amount 사용할 양(0 이상)
     * @param scopes 함께 차감할 범위 목록(예: 요청 전체와 특정 대상)
     * @throws SubmissionRejectedException 한도를 초과했거나 설정된 한도가 없는 경우
     */
    @Transactional
    public void consume(long requestId, String budgetType, long amount, List<Scope> scopes) {
        if (amount < 0) {
            throw new IllegalArgumentException("예산 사용량은 0 이상이어야 합니다: " + amount);
        }
        for (Scope scope : scopes) {
            if (!tryConsume(requestId, budgetType, amount, scope)) {
                throw new SubmissionRejectedException(Reason.BUDGET_EXCEEDED,
                        "예산 한도를 초과했습니다: " + budgetType + " / " + scope.type() + " " + scope.id());
            }
        }
    }

    private boolean tryConsume(long requestId, String budgetType, long amount, Scope scope) {
        if (add(requestId, budgetType, amount, scope)) {
            return true;
        }
        // 이 범위의 한도가 아직 없으면 application이 정한 기본 한도(*)를 복사해 만든다. 이미 있으면 한도를 넘은 것이다.
        int created = jdbc.update("""
                INSERT INTO request_budget (request_id, budget_type, limit_value, used_value, scope_type, scope_id)
                SELECT request_id, budget_type, limit_value, 0, scope_type, ?1 FROM request_budget
                WHERE request_id = ?2 AND scope_type = ?3 AND scope_id = ?4 AND budget_type = ?5
                ON CONFLICT DO NOTHING""",
                params(scope.id(), requestId, scope.type(), RequestBudget.EACH, budgetType));
        return created > 0 && add(requestId, budgetType, amount, scope);
    }

    private boolean add(long requestId, String budgetType, long amount, Scope scope) {
        // 사용량에 ?1을 더한다. 단, 더한 결과가 한도(limit_value) 이하일 때만 바뀐다.
        // 예: 한도 10, 사용량 8이면 2는 더할 수 있고 3은 더할 수 없다(0건).
        // 설정된 한도가 없어도 0건이다. 한도 검사와 증가를 한 문장으로 처리하므로 그사이에 다른 작업이 끼어들 수 없다.
        return jdbc.update("""
                UPDATE request_budget SET used_value = used_value + ?1
                WHERE request_id = ?2 AND scope_type = ?3 AND scope_id = ?4 AND budget_type = ?5
                AND used_value + ?1 <= limit_value""",
                params(amount, requestId, scope.type(), scope.id(), budgetType)) > 0;
    }

    /**
     * 현재 실행 중인 묶음을 조회한다. 묶음은 순서대로 하나씩 실행하므로, 정확히 하나일 때만 어느 묶음의 호출인지 알 수 있다.
     *
     * @throws SubmissionRejectedException 실행 중인 묶음이 하나가 아닌 경우
     */
    public AnalysisBatch requireRunningBatch(long requestId) {
        List<AnalysisBatch> running = jdbc.query(
                "SELECT * FROM analysis_batch WHERE request_id = ? AND status = 'RUNNING'",
                rowMapper(AnalysisBatch.class), requestId);
        if (running.size() != 1) {
            throw new SubmissionRejectedException(Reason.NO_RUNNING_BATCH,
                    "실행 중인 묶음을 하나로 정할 수 없습니다: " + running.size() + "개");
        }
        return running.getFirst();
    }

    /**
     * 현재 실행 중인 묶음이 이 세션의 묶음인지 확인한다. 이전 세션의 서버나 호출이 다음 묶음의 데이터와 한도를 사용하지 못하게 한다.
     *
     * @param batchId 세션을 시작할 때 정해진 묶음 ID
     * @throws SubmissionRejectedException 실행 중인 묶음이 하나가 아니거나 다른 묶음인 경우
     */
    public AnalysisBatch requireRunningBatch(long requestId, long batchId) {
        AnalysisBatch running = requireRunningBatch(requestId);
        if (running.id() != batchId) {
            throw new SubmissionRejectedException(Reason.BATCH_CLOSED, "이 세션의 묶음이 실행 중이 아닙니다: " + batchId);
        }
        return running;
    }

    private static Scope batchScope(AnalysisBatch batch) {
        return new Scope(BudgetScope.BATCH, Long.toString(batch.id()));
    }
}
