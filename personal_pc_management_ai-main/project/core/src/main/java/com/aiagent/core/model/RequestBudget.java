package com.aiagent.core.model;

/** request_budget 행 */
public record RequestBudget(
        long requestId,
        String budgetType,
        long limitValue,
        long usedValue,
        BudgetScope scopeType,
        String scopeId) {
}
