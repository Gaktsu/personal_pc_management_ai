package com.aiagent.mcpserver.tool;

import java.sql.SQLException;
import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.function.ToLongFunction;

import com.aiagent.core.model.AnalysisBatch;
import com.aiagent.core.model.AnalysisRequest;
import com.aiagent.core.model.BatchStage;
import com.aiagent.core.model.RequestBudget;
import com.aiagent.core.model.RequestStatus;
import com.aiagent.core.privacy.PersonalDataMasker;
import com.aiagent.core.repository.RequestAccessException;
import com.aiagent.core.repository.RequestRepository;
import com.aiagent.mcpserver.repository.BudgetUsageRepository;
import com.aiagent.mcpserver.repository.SubmissionRecorder;
import com.aiagent.mcpserver.repository.SubmissionRecorder.Outcome;
import com.aiagent.mcpserver.repository.SubmissionRejectedException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 모든 도구가 거치는 검사. 요청 ID와 묶음 ID는 서버를 실행할 때 고정되며 도구 입력으로 바꿀 수 없다.
 * 실행 중인 묶음이 서버의 묶음과 다르면 이전 세션의 호출이므로 거부한다.
 *
 * <p>요청 상태 확인과 호출 횟수 증가를 하나의 쓰기 트랜잭션으로 처리한다. 사용량은 DB에 남으므로 서버를 다시 실행해도
 * 초기화되지 않는다. 입력이 잘못된 호출도 횟수에 포함하고, 묶음마다 정해진 횟수를 넘으면 조회 도구를 차단한다.
 *
 * <p>제출은 검증, 한도 차감, 저장, 영수증을 하나의 트랜잭션으로 처리한다. 하나라도 실패하면 모두 취소되므로 저장하지 못한 제출이
 * 한도를 사용하거나, 한도를 사용하지 않은 제출이 저장되지 않는다. 거부된 제출은 조회와 별도로 센다.
 *
 * <p>도구는 별도 스레드에서 실행한다. 도구가 스스로 멈추지 못하는 파일 시스템 호출에 걸려도 정해진 시간 안에 응답한다.
 */
@Component
class ToolGuard {

    private static final Logger log = LoggerFactory.getLogger(ToolGuard.class);
    private static final int SQLITE_BUSY = 5;
    private static final int SQLITE_LOCKED = 6;
    /** 시간 제한에 걸린 도구가 확보한 결과를 기록하고 스스로 끝낼 수 있게 더 기다리는 시간 */
    private static final Duration FINISH_TIME = Duration.ofSeconds(5);
    /** 한 번에 전달할 수 있는 대상 수. 이보다 많은 입력은 도구가 거부한다 */
    static final int MAX_TARGETS = 20;
    private static final Duration SUBMIT_TIME_LIMIT = Duration.ofSeconds(10);

    private final long requestId;
    private final long batchId;
    private final SubmissionRecorder recorder;
    private final RequestRepository requests;
    private final BudgetUsageRepository budgets;
    private final PersonalDataMasker masker;
    private final Duration submitTimeLimit;
    private final Duration finishTime;
    // 응답하지 않는 작업이 남아 있어도 서버를 종료할 수 있도록 데몬 스레드를 사용한다.
    private final ExecutorService executor = Executors.newCachedThreadPool(
            Thread.ofPlatform().daemon().name("tool-", 0).factory());

    @Autowired
    ToolGuard(@Value("${pc-agent.mcp.request-id}") long requestId, @Value("${pc-agent.mcp.batch-id}") long batchId,
            SubmissionRecorder recorder, RequestRepository requests, BudgetUsageRepository budgets,
            PersonalDataMasker masker) {
        this(requestId, batchId, recorder, requests, budgets, masker, SUBMIT_TIME_LIMIT, FINISH_TIME);
    }

    ToolGuard(long requestId, long batchId, SubmissionRecorder recorder, RequestRepository requests,
            BudgetUsageRepository budgets, PersonalDataMasker masker, Duration submitTimeLimit, Duration finishTime) {
        this.requestId = requestId;
        this.batchId = batchId;
        this.recorder = recorder;
        this.requests = requests;
        this.budgets = budgets;
        this.masker = masker;
        this.submitTimeLimit = submitTimeLimit;
        this.finishTime = finishTime;
    }

    /**
     * 제출 하나의 공통 정보. 묶음 ID는 입력으로 받지 않고 서버 설정의 묶음을 사용한다.
     *
     * @param id 에이전트가 정한 제출 ID. 재시도할 때 같은 값을 사용한다
     * @param payloadHash 정규화한 제출 내용의 지문
     * @param stages 제출할 수 있는 단계
     * @param chargedTargets 대상별 제출 한도에서 차감할 대상
     * @param keepsReportBudget 그룹화 단계에서 완료 보고에 사용할 제출 한도를 남겨야 하면 true
     * @param write 쓰기 트랜잭션 안에서 내용을 검증하고 저장한 뒤 저장된 ID를 반환하는 작업
     * @param response 저장된 결과로 만들 응답
     */
    record Submission<T>(String id, String payloadHash, Set<BatchStage> stages, List<Long> chargedTargets,
            boolean keepsReportBudget, ToLongFunction<ToolCall> write, Function<Outcome, T> response) {
    }

    /**
     * 호출을 허용할 수 있으면 조회를 실행하고, 예외를 공통 오류 응답으로 바꾼다.
     *
     * @param tool 도구 이름(로그용)
     * @param timeLimit 실행 시간 제한
     * @param targetIds 입력으로 받은 대상 ID. 대상별 한도에서 차감한다. null이거나 null을 포함할 수 있다
     * @param query 허용된 요청으로 수행할 조회
     */
    <T> ToolResponse<T> run(String tool, Duration timeLimit, Collection<Long> targetIds,
            Function<ToolCall, ToolResponse<T>> query) {
        return execute(tool, timeLimit, RequestBudget.INVALID_INPUT, limit -> query.apply(begin(limit, targetIds)));
    }

    /**
     * 제출을 검증하고 기록한다. 같은 제출 ID와 내용의 재시도는 검증이나 차감 없이 처음의 결과를 반환한다.
     *
     * @param tool 제출 도구 이름
     * @param prepare 입력 형식을 검사하고 정규화하는 작업
     */
    <T> ToolResponse<T> submit(String tool, Supplier<Submission<T>> prepare) {
        return execute(tool, submitTimeLimit, RequestBudget.INVALID_SUBMISSION, limit -> {
            Submission<T> submission = prepare.get();
            Outcome outcome = recorder.submit(requestId, submission.id(), tool, submission.payloadHash(), () -> {
                long id = submission.write().applyAsLong(beginSubmission(limit, submission));
                // 시간 초과로 응답한 뒤에는 저장하지 않는다. 같은 제출 ID로 다시 시도할 수 있다.
                if (limit.isExceeded()) {
                    throw new ToolException(ToolErrorCode.TIME_LIMIT_EXCEEDED, "실행 시간 제한으로 저장하지 않았습니다.");
                }
                return id;
            });
            return ToolResponse.success(submission.response().apply(outcome));
        });
    }

    private <T> ToolResponse<T> execute(String tool, Duration timeLimit, String invalidBudget,
            Function<ToolCall.Limit, ToolResponse<T>> work) {
        ToolCall.Limit limit = new ToolCall.Limit(timeLimit);
        ToolResponse<T> response;
        try {
            response = await(executor.submit(() -> work.apply(limit)), limit, timeLimit);
        } catch (RuntimeException e) {
            ToolError error = toError(e, invalidBudget.equals(RequestBudget.INVALID_SUBMISSION));
            if (error.code() == ToolErrorCode.INTERNAL_ERROR || error.code() == ToolErrorCode.TEMPORARY_ERROR) {
                // 예외 메시지에는 실제 경로가 있을 수 있으므로 가린 내용만 남긴다.
                log.error("{}: {} {} at {}", tool, error.code(), masker.text(e.toString()),
                        e.getStackTrace().length == 0 ? "" : e.getStackTrace()[0]);
            }
            if (error.code().isInvalidInput()) {
                recordInvalidInput(invalidBudget);
            }
            response = ToolResponse.failed(null, error);
        }
        log.info("{}: {} {} ({}ms)", tool, response.status(), response.error() == null ? "" : response.error().code(),
                limit.elapsed().toMillis());
        return response;
    }

    long requestId() {
        return requestId;
    }

    /** 잘못된 입력을 이 세션의 묶음 횟수에 더한다. 기록하지 못해도 이미 정해진 오류 응답을 바꾸지 않는다. */
    void recordInvalidInput(String budgetType) {
        try {
            recorder.writeWhileOpen(requestId, () -> {
                // 끝난 묶음의 늦은 호출이 다음 묶음의 한도를 사용하지 않게 한다.
                budgets.requireRunningBatch(requestId, batchId);
                budgets.recordInvalidInput(requestId, budgetType);
                return null;
            });
        } catch (RuntimeException e) {
            log.warn("잘못된 입력 횟수를 기록하지 못함: {}", masker.text(e.toString()));
        }
    }

    private <T> ToolResponse<T> await(Future<ToolResponse<T>> running, ToolCall.Limit limit, Duration timeLimit) {
        try {
            return running.get(timeLimit.plus(finishTime).toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            limit.abandon();
            throw new ToolException(ToolErrorCode.TIME_LIMIT_EXCEEDED, "실행 시간 제한을 넘어 중단했습니다.");
        } catch (InterruptedException e) {
            limit.abandon();
            Thread.currentThread().interrupt();
            throw new IllegalStateException("도구 호출이 중단됨", e);
        } catch (ExecutionException e) {
            if (e.getCause() instanceof RuntimeException cause) {
                throw cause;
            }
            throw new IllegalStateException(e.getCause());
        }
    }

    private ToolCall begin(ToolCall.Limit limit, Collection<Long> targetIds) {
        List<Long> targets = targetIds == null || targetIds.size() > MAX_TARGETS ? List.of()
                : targetIds.stream().filter(Objects::nonNull).distinct().toList();
        return recorder.writeWhileOpen(requestId, () -> {
            AnalysisRequest request = requireCollected();
            AnalysisBatch batch = budgets.requireRunningBatch(requestId, batchId);
            Set<Long> exhausted = budgets.consumeCall(requestId, RequestBudget.QUERY, targets);
            requireInputAllowed(RequestBudget.INVALID_INPUT);
            return new ToolCall(request, batch, exhausted, limit, requests, budgets, recorder);
        });
    }

    /** 단계와 한도를 확인한다. 검증에 실패하면 여기서 차감한 한도도 함께 되돌아간다. */
    private ToolCall beginSubmission(ToolCall.Limit limit, Submission<?> submission) {
        AnalysisRequest request = requireCollected();
        AnalysisBatch batch = budgets.requireRunningBatch(requestId, batchId);
        if (request.status() != statusOf(batch.stage())) {
            throw new ToolException(ToolErrorCode.REQUEST_NOT_READY, "요청의 진행 단계와 실행 중인 묶음의 단계가 다릅니다.");
        }
        if (!submission.stages().contains(batch.stage())) {
            throw new ToolException(ToolErrorCode.STAGE_NOT_ALLOWED, "현재 단계(" + batch.stage() + ")에서는 사용할 수 없는 제출입니다.");
        }
        requireInputAllowed(RequestBudget.INVALID_SUBMISSION);
        Set<Long> exhausted = budgets.consumeCall(requestId, RequestBudget.SUBMIT, submission.chargedTargets());
        if (submission.keepsReportBudget() && batch.stage() == BatchStage.GROUPING
                && budgets.remainingCalls(requestId, RequestBudget.SUBMIT, batch) < 1) {
            throw new ToolException(ToolErrorCode.BUDGET_EXCEEDED,
                    "마지막 제출 한도는 그룹화 완료 보고에 사용해야 합니다. complete_grouping을 호출하세요.");
        }
        return new ToolCall(request, batch, exhausted, limit, requests, budgets, recorder);
    }

    private AnalysisRequest requireCollected() {
        AnalysisRequest request = requests.findById(requestId).orElseThrow();
        if (request.status() == RequestStatus.COLLECTING) {
            throw new ToolException(ToolErrorCode.REQUEST_NOT_READY, "초기 수집이 끝나지 않은 요청입니다.");
        }
        return request;
    }

    private void requireInputAllowed(String budgetType) {
        if (budgets.isInvalidInputExhausted(requestId, budgetType)) {
            throw new ToolException(ToolErrorCode.INVALID_INPUT_LIMIT, budgetType.equals(RequestBudget.INVALID_INPUT)
                    ? "잘못된 입력이 반복되어 이번 묶음의 조회를 중단했습니다. 지금까지 확보한 근거로 판단해 제출하세요."
                    : "잘못된 제출이 반복되어 이번 묶음의 제출을 중단했습니다. 이미 기록된 제출은 유지됩니다.");
        }
    }

    private static RequestStatus statusOf(BatchStage stage) {
        return switch (stage) {
            case BATCH_ANALYSIS -> RequestStatus.ANALYZING;
            case GROUPING -> RequestStatus.GROUPING;
            case REANALYSIS -> RequestStatus.REANALYZING;
        };
    }

    private static ToolError toError(RuntimeException e, boolean submission) {
        if (e instanceof ToolException tool) {
            return tool.toError();
        }
        if (e instanceof SubmissionRejectedException rejected) {
            switch (rejected.reason()) {
                case REQUEST_CLOSED -> {
                    return ToolError.of(ToolErrorCode.REQUEST_CLOSED, "종료되었거나 취소된 요청입니다. 더 진행할 수 없습니다.");
                }
                case BATCH_CLOSED -> {
                    return ToolError.of(ToolErrorCode.BATCH_CLOSED,
                            "이 세션에 배정된 분석 묶음이 끝났습니다. 이 세션에서는 더 진행할 수 없습니다.");
                }
                case BUDGET_EXCEEDED -> {
                    return ToolError.of(ToolErrorCode.BUDGET_EXCEEDED, submission
                            ? "제출 도구의 호출 한도를 모두 사용했습니다. 이미 기록된 제출은 유지됩니다."
                            : "조회 도구의 호출 한도를 모두 사용했습니다. 지금까지 확보한 근거로 판단해 제출하세요.");
                }
                case NO_RUNNING_BATCH -> {
                    return ToolError.of(ToolErrorCode.REQUEST_NOT_READY, "실행 중인 분석 묶음이 없습니다.");
                }
                case SUBMISSION_ID_CONFLICT -> {
                    return ToolError.of(ToolErrorCode.SUBMISSION_CONFLICT,
                            "이미 처리한 제출 ID로 다른 내용을 보냈습니다. 새 내용은 새 제출 ID로 제출하세요.");
                }
            }
        }
        if (e instanceof RequestAccessException) {
            return ToolError.of(ToolErrorCode.REQUEST_NOT_FOUND, "분석 요청을 찾을 수 없습니다.");
        }
        for (Throwable cause = e; cause != null; cause = cause.getCause()) {
            if (cause instanceof SQLException sql
                    && (sql.getErrorCode() == SQLITE_BUSY || sql.getErrorCode() == SQLITE_LOCKED)) {
                return ToolError.of(ToolErrorCode.TEMPORARY_ERROR, "저장소가 사용 중입니다. 잠시 후 다시 시도하세요.");
            }
        }
        return ToolError.of(ToolErrorCode.INTERNAL_ERROR, submission ? "저장하지 못했습니다." : "조회하지 못했습니다.");
    }
}
