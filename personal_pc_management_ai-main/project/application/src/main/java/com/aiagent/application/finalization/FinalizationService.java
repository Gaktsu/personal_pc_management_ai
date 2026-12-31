package com.aiagent.application.finalization;

import java.time.Instant;

import com.aiagent.application.finalization.RequestResultView.Completion;
import com.aiagent.application.finalization.RequestResultView.Storage;
import com.aiagent.application.repository.FinalizationQueryRepository;
import com.aiagent.application.repository.RequestCleanupRepository;
import com.aiagent.application.repository.RequestControlRepository;
import com.aiagent.application.repository.RequestSnapshot;
import com.aiagent.core.model.CollectionStatus;
import com.aiagent.core.model.EndType;
import com.aiagent.core.model.RequestStatus;
import com.aiagent.core.repository.RequestAccessException;
import com.aiagent.core.repository.RequestRepository;
import com.aiagent.core.repository.TargetRepository;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 분석 요청을 종료한다. 두 개의 짧은 트랜잭션으로 나누어 처리한다.
 *
 * <ol>
 * <li>쓰기 잠금을 얻어 요청을 종료 상태로 바꾸고(이후 제출 차단) 반영 계획과 화면 결과를 만든다.
 * <li>계획을 다시 만들어 그 사이 변경이 없었는지 확인한 뒤, 확정 반영과 임시 데이터 정리를 함께 커밋한다.
 * </ol>
 *
 * <p>complete, cancel, fail이 경합하면 DB에 종료를 기록한 처리 하나만 유효하고 나머지는 {@link RequestAccessException}으로
 * 끝난다. 저장이나 정리에 실패한 요청은 종료 상태로 남으므로 제출은 계속 차단되고, 같은 처리나 fail로 다시 정리할 수 있다.
 */
@Service
public class FinalizationService {

    private static final Logger log = LoggerFactory.getLogger(FinalizationService.class);

    private final TransactionTemplate transaction;
    private final RequestControlRepository control;
    private final RequestRepository requests;
    private final FinalizationQueryRepository query;
    private final TargetRepository targets;
    private final FinalizationApplier applier;
    private final RequestCleanupRepository cleanup;

    public FinalizationService(TransactionTemplate transaction, RequestControlRepository control,
            RequestRepository requests, FinalizationQueryRepository query, TargetRepository targets,
            FinalizationApplier applier, RequestCleanupRepository cleanup) {
        this.transaction = transaction;
        this.control = control;
        this.requests = requests;
        this.query = query;
        this.targets = targets;
        this.applier = applier;
        this.cleanup = cleanup;
    }

    /**
     * 분석을 끝내고 검증된 결과를 확정한다. 정상 완료인지 일부 완료인지는 저장된 상태로 판단한다.
     * 이미 취소 요청된 요청이면 확정하지 않고 사용자 중단으로 처리한다.
     * 초기 탐색을 실행하지 않았거나 끝까지 마치지 못한 요청이면 확정하지 않고 {@link #fail}로 처리한다.
     *
     * @param requestId 분석 요청 ID
     * @param input     DB만으로 알 수 없는 확인 결과. 없으면 {@link FinalizationInput#NONE}
     * @return 화면에 표시할 결과. 저장에 실패하면 storage가 SAVE_FAILED이고 확정 데이터와 임시 데이터는 그대로 남는다
     * @throws RequestAccessException 없거나 이미 종료 처리된 요청이거나, 저장하기 전에 fail이 종료를 넘겨받은 경우
     */
    public RequestResultView complete(long requestId, FinalizationInput input) {
        requireNoTransaction();
        Instant endedAt = Instant.now();
        CollectionStatus[] collection = new CollectionStatus[1];
        FinalizationPlan plan = transaction.execute(status -> {
            RequestSnapshot snapshot = lockAndLoad(requestId);
            collection[0] = snapshot.request().collectionStatus();
            if (snapshot.request().cancelRequestedAt() != null) {
                return null;
            }
            if (collection[0] != CollectionStatus.COMPLETED && snapshot.request().status() != RequestStatus.ENDED) {
                return null;
            }
            if (!control.end(requestId, EndType.COMPLETE)) {
                throw new RequestAccessException("이미 종료 처리된 요청입니다: " + requestId);
            }
            return plan(snapshot, input, endedAt);
        });
        if (plan == null) {
            return requests.isCancelRequested(requestId) ? cancel(requestId)
                    : fail(requestId, collection[0] == CollectionStatus.NOT_STARTED ? "초기 탐색을 실행하지 않았습니다."
                            : "초기 탐색이 끝나지 않았거나 오류로 중단되었습니다.");
        }
        try {
            transaction.executeWithoutResult(status -> {
                RequestSnapshot snapshot = lockAndLoad(requestId);
                if (snapshot.request().endType() != EndType.COMPLETE) {
                    throw new RequestAccessException("다른 종료 처리가 먼저 요청을 종료했습니다: " + requestId);
                }
                if (!plan.equals(plan(snapshot, input, endedAt))) {
                    throw new IllegalStateException("반영 계획을 만든 뒤 요청이나 제출 정보가 변경되었습니다.");
                }
                applier.apply(plan, endedAt);
            });
        } catch (RequestAccessException e) {
            throw e;
        } catch (RuntimeException e) {
            log.error("분석 결과 저장 실패: requestId={}", requestId, e);
            return plan.unsavedView().withStorage(Storage.SAVE_FAILED, false, "결과를 저장하지 못해 이전 정보를 유지했습니다.");
        }
        return plan.view().withStorage(Storage.SAVED, true, null);
    }

    /**
     * 사용자 중단을 처리한다. 확정 데이터는 변경하지 않고 요청의 임시 데이터만 정리한다.
     * 정리에 실패한 요청에 다시 호출할 수 있다.
     *
     * @param requestId 분석 요청 ID
     * @return 중단 전까지 확보한 결과
     * @throws RequestAccessException 없는 요청이거나, 다른 종료 처리가 먼저 종료한 요청인 경우
     */
    public RequestResultView cancel(long requestId) {
        requireNoTransaction();
        Instant endedAt = Instant.now();
        RequestResultView view = transaction.execute(status -> {
            RequestSnapshot snapshot = lockAndLoad(requestId);
            boolean cancelRecorded = snapshot.request().cancelRequestedAt() != null || control.requestCancel(requestId, endedAt);
            if (!cancelRecorded || !control.end(requestId, EndType.CANCEL)) {
                throw new RequestAccessException("이미 종료 처리된 요청은 취소할 수 없습니다: " + requestId);
            }
            return viewWithoutApplying(snapshot, Completion.CANCELLED, "사용자가 분석을 중단했습니다.", endedAt);
        });
        return cleanUp(view);
    }

    /**
     * 전체 분석을 계속할 수 없는 오류를 처리한다. 확정 데이터는 변경하지 않고 요청의 임시 데이터만 정리한다.
     * 저장이나 정리에 실패해 남은 요청을 정리할 때도 사용할 수 있다. 확정이 진행 중이면 종료를 넘겨받아 확정을 막는다.
     * 취소로 종료된 요청은 {@link #cancel}로 정리해야 한다.
     *
     * @param requestId 분석 요청 ID
     * @param reason    화면에 표시할 오류 이유. 개인정보와 실제 경로를 포함하지 않아야 한다
     * @return 오류 전까지 확보한 결과
     * @throws RequestAccessException 없거나 이미 정리된 요청이거나, 취소로 종료된 요청인 경우
     */
    public RequestResultView fail(long requestId, String reason) {
        requireNoTransaction();
        Instant endedAt = Instant.now();
        RequestResultView view = transaction.execute(status -> {
            RequestSnapshot snapshot = lockAndLoad(requestId);
            if (!control.end(requestId, EndType.FAIL)) {
                throw new RequestAccessException("이미 취소로 종료된 요청입니다: " + requestId);
            }
            return viewWithoutApplying(snapshot, Completion.FAILED, reason, endedAt);
        });
        return cleanUp(view);
    }

    private RequestResultView cleanUp(RequestResultView view) {
        try {
            cleanup.deleteRequest(view.requestId());
            return view.withStorage(Storage.NOT_APPLIED, true, view.message());
        } catch (RuntimeException e) {
            log.error("임시 데이터 정리 실패: requestId={}", view.requestId(), e);
            return view;
        }
    }

    /** 쓰기 잠금을 먼저 얻으므로 이 트랜잭션이 끝날 때까지 다른 연결의 제출이나 취소가 끼어들 수 없다. */
    private RequestSnapshot lockAndLoad(long requestId) {
        if (!control.lock(requestId)) {
            throw new RequestAccessException("없거나 이미 정리된 요청입니다: " + requestId);
        }
        return query.load(requestId);
    }

    private FinalizationPlan plan(RequestSnapshot snapshot, FinalizationInput input, Instant endedAt) {
        return new FinalizationPlanner(query, targets, snapshot, input, endedAt).plan();
    }

    private RequestResultView viewWithoutApplying(RequestSnapshot snapshot, Completion completion, String message,
            Instant endedAt) {
        return new FinalizationPlanner(query, targets, snapshot, FinalizationInput.NONE, endedAt)
                .viewWithoutApplying(completion, message);
    }

    /** 바깥 트랜잭션에 참여하면 저장 실패를 되돌리거나 커밋 결과를 확인할 수 없으므로 허용하지 않는다. */
    private static void requireNoTransaction() {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("요청 종료는 다른 트랜잭션 안에서 실행할 수 없습니다.");
        }
    }
}
