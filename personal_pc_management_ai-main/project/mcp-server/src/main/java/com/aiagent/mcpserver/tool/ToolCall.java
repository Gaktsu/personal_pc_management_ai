package com.aiagent.mcpserver.tool;

import java.time.Duration;
import java.util.Set;
import java.util.function.Supplier;

import com.aiagent.core.model.AnalysisBatch;
import com.aiagent.core.model.AnalysisRequest;
import com.aiagent.core.repository.RequestRepository;
import com.aiagent.mcpserver.repository.BudgetUsageRepository;
import com.aiagent.mcpserver.repository.SubmissionRecorder;
import com.aiagent.mcpserver.repository.SubmissionRejectedException;
import com.aiagent.mcpserver.repository.SubmissionRejectedException.Reason;

/** 도구 호출 하나의 실행 시간, 취소, 대상별 한도를 확인한다. 오래 걸리는 작업은 중간중간 확인해야 한다. */
class ToolCall {

    private static final Duration CANCEL_CHECK_INTERVAL = Duration.ofMillis(200);

    private final AnalysisRequest request;
    private final AnalysisBatch batch;
    private final Set<Long> exhaustedTargets;
    private final Limit limit;
    private final RequestRepository requests;
    private final BudgetUsageRepository budgets;
    private final SubmissionRecorder recorder;
    private long checkedAt = System.nanoTime();
    private SubmissionRejectedException closed;

    /** 실행 시간 제한. 응답을 이미 반환했으면 작업이 뒤늦게 끝나도 기록하지 못하게 한다. */
    static final class Limit {

        private final long startedAt = System.nanoTime();
        private final Duration duration;
        private volatile boolean abandoned;

        Limit(Duration duration) {
            this.duration = duration;
        }

        void abandon() {
            abandoned = true;
        }

        boolean isExceeded() {
            return abandoned || elapsed().compareTo(duration) >= 0;
        }

        Duration elapsed() {
            return Duration.ofNanos(System.nanoTime() - startedAt);
        }
    }

    ToolCall(AnalysisRequest request, AnalysisBatch batch, Set<Long> exhaustedTargets, Limit limit,
            RequestRepository requests, BudgetUsageRepository budgets, SubmissionRecorder recorder) {
        this.request = request;
        this.batch = batch;
        this.exhaustedTargets = exhaustedTargets;
        this.limit = limit;
        this.requests = requests;
        this.budgets = budgets;
        this.recorder = recorder;
    }

    AnalysisRequest request() {
        return request;
    }

    /** 호출을 시작할 때 실행 중이던 이 세션의 묶음. 도구 입력으로 바꿀 수 없다. */
    AnalysisBatch batch() {
        return batch;
    }

    /** @throws ToolException 이 대상의 호출 한도를 모두 사용한 경우 */
    void requireBudget(long targetId) {
        if (exhaustedTargets.contains(targetId)) {
            throw new ToolException(ToolErrorCode.TARGET_BUDGET_EXCEEDED,
                    "이 대상의 호출 한도를 모두 사용했습니다. 지금까지 확보한 내용을 유지하고 다른 대상을 진행하세요.");
        }
    }

    /**
     * 계속 실행해도 되는지 확인한다.
     *
     * @throws ToolException 실행 시간 제한을 넘은 경우
     * @throws SubmissionRejectedException 요청이 종료·취소되었거나 이 호출의 묶음이 끝난 경우
     */
    void check() {
        if (isClosed()) {
            throw closed;
        }
        if (limit.isExceeded()) {
            throw new ToolException(ToolErrorCode.TIME_LIMIT_EXCEEDED, "실행 시간 제한으로 조회하지 않았습니다.");
        }
    }

    /** 파일 탐색을 멈춰야 하면 true. 멈춘 뒤에는 이유를 구분하기 위해 요청 상태를 다시 확인해야 한다. */
    boolean shouldStop() {
        return limit.isExceeded() || isClosed();
    }

    /**
     * 요청, 단계, 묶음이 호출을 시작할 때와 같고 응답을 아직 반환하지 않았을 때만 기록한다.
     * 잠금을 기다리는 동안 바뀔 수 있으므로 잠근 뒤에 확인한다.
     */
    <T> T write(Supplier<T> work) {
        return recorder.writeWhileOpen(request.id(), () -> {
            if (limit.abandoned) {
                throw new ToolException(ToolErrorCode.TIME_LIMIT_EXCEEDED, "실행 시간 제한으로 기록하지 않았습니다.");
            }
            requireSameSession();
            return work.get();
        });
    }

    /** 항목마다 DB를 조회하지 않도록 일정 시간마다 요청과 묶음의 상태를 확인한다. */
    private boolean isClosed() {
        if (closed == null && System.nanoTime() - checkedAt >= CANCEL_CHECK_INTERVAL.toNanos()) {
            try {
                requireSameSession();
            } catch (SubmissionRejectedException e) {
                closed = e;
            }
            checkedAt = System.nanoTime();
        }
        return closed != null;
    }

    private void requireSameSession() {
        AnalysisRequest now = requests.findById(request.id()).filter(AnalysisRequest::isOpen).orElseThrow(
                () -> new SubmissionRejectedException(Reason.REQUEST_CLOSED, "종료되었거나 취소된 요청입니다."));
        budgets.requireRunningBatch(request.id(), batch.id());
        if (now.status() != request.status()) {
            throw new SubmissionRejectedException(Reason.BATCH_CLOSED, "호출을 시작한 뒤 요청의 단계가 바뀌었습니다.");
        }
    }
}
