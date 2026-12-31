package com.aiagent.application.collection;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Function;

import com.aiagent.application.repository.RequestControlRepository;
import com.aiagent.application.repository.ScanRecordRepository;
import com.aiagent.core.model.AnalysisRequest;
import com.aiagent.core.model.CollectionStatus;
import com.aiagent.core.model.RequestStatus;
import com.aiagent.core.model.TargetObservation;
import com.aiagent.core.program.InstalledProgramRecorder;
import com.aiagent.core.program.InstalledProgramScan;
import com.aiagent.core.program.InstalledProgramScanner;
import com.aiagent.core.repository.RequestAccessException;
import com.aiagent.core.repository.RequestRepository;
import com.aiagent.core.scan.FileScanner;
import com.aiagent.core.scan.SafetyScanPolicy;
import com.aiagent.core.scan.ScanPolicy;
import com.aiagent.core.scan.ScanSummary;
import com.aiagent.core.scan.VolumeIdentity;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 분석 요청을 만들고 초기 탐색 결과와 변경 상태를 요청의 임시 저장소에 기록한다.
 *
 * <p>확정 데이터는 읽기만 한다. 탐색은 트랜잭션 밖에서 하고 결과만 짧은 트랜잭션으로 나누어 저장하므로,
 * 기록이 끝나기 전(COLLECTING)의 관찰값은 나중에 폐기될 수 있다. 에이전트에는 ANALYZING 이후에만 제공해야 한다.
 *
 * <p>요청을 종료하지 않는다. 취소되거나 예외가 발생하면 호출자가 FinalizationService의 cancel이나 fail을 호출해야 한다.
 */
@Service
public class CollectionService {

    private static final Duration CANCEL_CHECK_INTERVAL = Duration.ofMillis(200);

    private final TransactionTemplate transaction;
    private final RequestControlRepository control;
    private final RequestRepository requests;
    private final ScanRecorder recorder;
    private final MissingTargetFinder missingTargets;
    private final ScanRecordRepository records;
    private final InstalledProgramScanner programScanner;
    private final InstalledProgramRecorder programRecorder;
    private final Function<Path, ScanPolicy> policies;

    @Autowired
    public CollectionService(TransactionTemplate transaction, RequestControlRepository control,
            RequestRepository requests, ScanRecorder recorder, MissingTargetFinder missingTargets,
            ScanRecordRepository records, InstalledProgramScanner programScanner,
            InstalledProgramRecorder programRecorder) {
        this(transaction, control, requests, recorder, missingTargets, records, programScanner, programRecorder,
                SafetyScanPolicy::forStoredRoot);
    }

    /** @param policies 저장된 시작 경로로 탐색 정책을 만든다. 테스트에서 파일 시스템 변화를 끼워 넣을 때 사용한다 */
    CollectionService(TransactionTemplate transaction, RequestControlRepository control, RequestRepository requests,
            ScanRecorder recorder, MissingTargetFinder missingTargets, ScanRecordRepository records,
            InstalledProgramScanner programScanner, InstalledProgramRecorder programRecorder,
            Function<Path, ScanPolicy> policies) {
        this.transaction = transaction;
        this.control = control;
        this.requests = requests;
        this.recorder = recorder;
        this.missingTargets = missingTargets;
        this.records = records;
        this.programScanner = programScanner;
        this.programRecorder = programRecorder;
        this.policies = policies;
    }

    /**
     * 분석 요청을 만든다. 시작 경로가 링크이면 이 시점의 실제 경로를 저장하며, 이후에는 그 경로만 허용한다.
     *
     * @param root 사용자가 지정한 시작 경로
     * @param minSizeBytes 분석 대상으로 선별할 최소 용량. 0이면 용량으로 제외하지 않는다
     * @param settings 한도 등 요청 설정(JSON 문자열)
     * @return 새로 발급된 요청 ID
     */
    public long createRequest(Path root, long minSizeBytes, String settings) {
        if (!root.isAbsolute() || minSizeBytes < 0) {
            throw new IllegalArgumentException("시작 경로는 절대 경로여야 하고 최소 용량은 0 이상이어야 합니다.");
        }
        Path real;
        try {
            real = root.toRealPath();
        } catch (IOException e) {
            real = root.normalize();
        }
        return control.create(real.toString(), minSizeBytes, settings, Instant.now());
    }

    /**
     * 요청의 시작 경로를 탐색하고, 관찰값과 변경 상태를 기록한다. 요청마다 한 번만 호출할 수 있다.
     *
     * <p>일부 항목을 조회하지 못해도 끝까지 탐색했으면 COMPLETED로, 예외로 중단되면 FAILED로 기록한다.
     * COMPLETED가 아닌 요청은 선별하거나 확정할 수 없다.
     *
     * @param requestId 분석 요청 ID
     * @return 탐색 결과
     * @throws RequestAccessException 없거나 종료되었거나 이미 탐색을 시작한 요청인 경우
     */
    public CollectionResult collect(long requestId) {
        AnalysisRequest request = requireCollecting(requestId);
        if (!control.startCollection(requestId) && !requests.isCancelRequested(requestId)) {
            throw new RequestAccessException("이미 탐색을 시작한 요청입니다: " + requestId);
        }
        try {
            return collect(request);
        } catch (RuntimeException | Error e) {
            try {
                control.endCollection(requestId, CollectionStatus.FAILED);
            } catch (RuntimeException recordFailure) {
                // 기록하지 못해도 RUNNING으로 남으므로 완료된 탐색으로 처리되지 않는다.
                e.addSuppressed(recordFailure);
            }
            throw e;
        }
    }

    /**
     * 설치 프로그램 목록을 조회해 이전 확정 정보와 비교하고 기록한다. 대상을 선별하기 전에 호출해야 하며, 다시 호출하면
     * 이전 관찰값을 대체한다. 호출하지 않으면 설치 정보를 근거로 하는 기존 판단은 재사용되지 않는다.
     *
     * <p>일부나 전체 목록을 읽지 못해도 예외를 던지지 않고, 실패를 기록한 뒤 해당 프로그램을 미확인으로 남긴다.
     *
     * @param requestId 분석 요청 ID
     * @return 출처별 조회 결과와 변경 상태별 프로그램 ID
     * @throws RequestAccessException 없거나 종료되었거나 이미 선별을 마친 요청인 경우
     */
    public ProgramCollectionResult collectPrograms(long requestId) {
        requireCollecting(requestId);
        InstalledProgramScan scan = programScanner.scan();
        AtomicReference<ProgramCollectionResult> result = new AtomicReference<>(
                new ProgramCollectionResult(true, scan.sources(), Map.of()));
        write(requestId, () -> result.set(
                new ProgramCollectionResult(false, scan.sources(), programRecorder.record(requestId, scan))));
        return result.get();
    }

    private CollectionResult collect(AnalysisRequest request) {
        long requestId = request.id();
        ScanPolicy policy = policies.apply(Path.of(request.rootPath()));
        FileScanner scanner = new FileScanner();
        BooleanSupplier cancelled = cancelCheck(requestId);
        ScanRecorder.Session session = recorder.start(requestId, request.rootPath(), work -> write(requestId, work));
        Path root = Path.of(request.rootPath());
        String volumeId = VolumeIdentity.of(root);
        ScanSummary scan = scanner.scan(root, policy, cancelled, session);
        session.flush();
        if (!scan.cancelled()) {
            List<TargetObservation> missing = missingTargets.find(requestId, request.rootPath(), scan.root().issue(),
                    scanner, policy, volumeId, cancelled);
            if (volumeId != null && !volumeId.equals(VolumeIdentity.of(root))) {
                // 도중에 장치가 바뀌었으면 어느 장치에서 확인한 결과인지 알 수 없다.
                missing = missingTargets.find(requestId, request.rootPath(), scan.root().issue(), scanner, policy, null,
                        cancelled);
                volumeId = null;
            }
            if (!cancelled.getAsBoolean()) {
                finish(requestId, missing, volumeId);
            }
        }
        return new CollectionResult(scan.cancelled() || requests.isCancelRequested(requestId), scan.root().issue(),
                scan.fileCount(), scan.directoryCount(), scan.failureCount());
    }

    /** 남은 결과와 탐색 완료를 함께 기록하므로, 일부만 기록된 탐색이 완료된 것으로 보이지 않는다. */
    private void finish(long requestId, List<TargetObservation> missing, String volumeId) {
        write(requestId, () -> {
            missing.forEach(recorder::save);
            records.saveVolume(requestId, volumeId);
            control.endCollection(requestId, CollectionStatus.COMPLETED);
        });
    }

    /** 취소된 요청에는 더 기록하지 않는다. 확인과 저장 사이에 취소가 끼어들지 않도록 쓰기 잠금을 먼저 얻는다. */
    private void write(long requestId, Runnable work) {
        transaction.executeWithoutResult(status -> {
            if (!control.lock(requestId)) {
                throw new RequestAccessException("없거나 이미 정리된 요청입니다: " + requestId);
            }
            if (requireCollecting(requestId).cancelRequestedAt() == null) {
                work.run();
            }
        });
    }

    private AnalysisRequest requireCollecting(long requestId) {
        return requests.findById(requestId).filter(request -> request.status() == RequestStatus.COLLECTING)
                .orElseThrow(() -> new RequestAccessException("탐색 중인 요청이 아닙니다: " + requestId));
    }

    /** 항목마다 DB를 조회하지 않도록 일정 시간마다 취소 여부를 확인한다. */
    private BooleanSupplier cancelCheck(long requestId) {
        return new BooleanSupplier() {
            private boolean cancelled = requests.isCancelRequested(requestId);
            private long checkedAt = System.nanoTime();

            @Override
            public boolean getAsBoolean() {
                if (!cancelled && System.nanoTime() - checkedAt >= CANCEL_CHECK_INTERVAL.toNanos()) {
                    // 다른 처리가 요청을 종료했다면 계속 탐색할 이유가 없으므로 예외로 끝낸다.
                    cancelled = requireCollecting(requestId).cancelRequestedAt() != null;
                    checkedAt = System.nanoTime();
                }
                return cancelled;
            }
        };
    }
}
