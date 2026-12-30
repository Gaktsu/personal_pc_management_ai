package com.aiagent.mcpserver.repository;

import static com.aiagent.core.database.SqlValues.params;

import java.util.List;

import com.aiagent.core.model.BudgetScope;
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
            // 사용량에 ?1을 더한다. 단, 더한 결과가 한도(limit_value) 이하일 때만 바뀐다.
            // 예: 한도 10, 사용량 8이면 2는 더할 수 있고 3은 더할 수 없다(0건).
            // 설정된 한도가 없어도 0건이다. 한도 검사와 증가를 한 문장으로 처리하므로 그사이에 다른 작업이 끼어들 수 없다.
            int updated = jdbc.update("""
                    UPDATE request_budget SET used_value = used_value + ?1
                    WHERE request_id = ?2 AND scope_type = ?3 AND scope_id = ?4 AND budget_type = ?5
                    AND used_value + ?1 <= limit_value""",
                    params(amount, requestId, scope.type(), scope.id(), budgetType));
            if (updated == 0) {
                throw new SubmissionRejectedException(Reason.BUDGET_EXCEEDED,
                        "예산 한도를 초과했습니다: " + budgetType + " / " + scope.type() + " " + scope.id());
            }
        }
    }
}
