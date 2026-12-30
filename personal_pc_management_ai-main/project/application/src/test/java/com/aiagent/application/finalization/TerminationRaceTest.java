package com.aiagent.application.finalization;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.stream.Stream;

import com.aiagent.application.finalization.RequestResultView.Completion;
import com.aiagent.application.finalization.RequestResultView.Storage;
import com.aiagent.core.repository.RequestAccessException;

import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;

/** complete, cancel, fail이 경합해도 하나의 종료 처리만 유효한지 확인한다. */
class TerminationRaceTest extends FinalizationTestSupport {

    @Test
    void 저장하기_전에_실패_처리가_넘겨받으면_확정하지_않는다() {
        long target = prepareSimpleReplacement();
        RequestResultView[] failed = new RequestResultView[1];
        FinalizationService original = service;
        FinalizationService interrupted = interruptedBy(() -> failed[0] = original.fail(request, "오류"));

        assertThatThrownBy(() -> interrupted.complete(request, FinalizationInput.NONE))
                .isInstanceOf(RequestAccessException.class);

        assertThat(failed[0].completion()).isEqualTo(Completion.FAILED);
        assertThat(resultOf(target).get("purpose")).isEqualTo("old");
        assertThat(temporaryRows()).isZero();
    }

    /** 실패 처리가 종료를 기록하고 아직 정리하지 못한 사이에 확정이 진행되는 경우 */
    @Test
    void 실패_처리가_정리를_끝내기_전에도_확정이_끼어들_수_없다() throws Exception {
        long target = prepareSimpleReplacement();
        CountDownLatch cleaning = new CountDownLatch(1);
        CountDownLatch finish = new CountDownLatch(1);
        doAnswer(call -> {
            cleaning.countDown();
            assertThat(finish.await(5, TimeUnit.SECONDS)).isTrue();
            return call.callRealMethod();
        }).when(cleanup).deleteRequest(anyLong());
        FinalizationService original = service;
        CompletableFuture<?>[] fail = new CompletableFuture<?>[1];
        FinalizationService interrupted = interruptedBy(() -> {
            fail[0] = CompletableFuture.supplyAsync(() -> original.fail(request, "오류"));
            await(cleaning);
        });

        assertThatThrownBy(() -> interrupted.complete(request, FinalizationInput.NONE))
                .isInstanceOf(RequestAccessException.class);
        finish.countDown();

        RequestResultView view = (RequestResultView) fail[0].get(5, TimeUnit.SECONDS);
        assertThat(view.completion()).isEqualTo(Completion.FAILED);
        assertThat(view.temporaryDataCleaned()).isTrue();
        assertThat(resultOf(target).get("purpose")).isEqualTo("old");
    }

    @Test
    void 정리에_실패한_취소는_취소로만_다시_정리할_수_있다() {
        prepareSimpleReplacement();
        Map<String, List<Map<String, Object>>> before = snapshot(CONFIRMED_TABLES);
        doThrow(new DataIntegrityViolationException("주입한 오류")).doCallRealMethod().when(cleanup).deleteRequest(anyLong());

        assertThat(service.cancel(request).temporaryDataCleaned()).isFalse();

        assertThatThrownBy(() -> service.fail(request, "오류")).isInstanceOf(RequestAccessException.class);
        assertThat(jdbc.queryForObject("SELECT end_type FROM analysis_request WHERE id = ?", String.class, request))
                .isEqualTo("CANCEL");
        assertThat(service.cancel(request).temporaryDataCleaned()).isTrue();
        assertThat(temporaryRows()).isZero();
        assertThat(snapshot(CONFIRMED_TABLES)).isEqualTo(before);
    }

    @Test
    void 정리에_실패한_실패_처리는_취소하거나_확정할_수_없다() {
        long target = prepareSimpleReplacement();
        doThrow(new DataIntegrityViolationException("주입한 오류")).doCallRealMethod().when(cleanup).deleteRequest(anyLong());

        assertThat(service.fail(request, "오류").temporaryDataCleaned()).isFalse();

        assertThatThrownBy(() -> service.cancel(request)).isInstanceOf(RequestAccessException.class);
        assertThatThrownBy(() -> service.complete(request, FinalizationInput.NONE)).isInstanceOf(RequestAccessException.class);
        assertThat(service.fail(request, "오류").temporaryDataCleaned()).isTrue();
        assertThat(resultOf(target).get("purpose")).isEqualTo("old");
        assertThat(temporaryRows()).isZero();
    }

    /** 취소가 종료를 맡고 정리하기 전에 완료를 호출하면 취소로 처리한다. 정리가 겹쳐도 결과는 같다. */
    @Test
    void 취소가_정리하는_중에_완료를_호출해도_취소로만_끝난다() {
        long target = prepareSimpleReplacement();
        RequestResultView[] completed = new RequestResultView[1];
        doAnswer(call -> {
            completed[0] = CompletableFuture.supplyAsync(() -> service.complete(request, FinalizationInput.NONE))
                    .get(5, TimeUnit.SECONDS);
            return call.callRealMethod();
        }).doCallRealMethod().when(cleanup).deleteRequest(anyLong());

        RequestResultView cancelled = service.cancel(request);

        assertThat(List.of(cancelled.completion(), completed[0].completion())).containsOnly(Completion.CANCELLED);
        assertThat(resultOf(target).get("purpose")).isEqualTo("old");
        assertThat(temporaryRows()).isZero();
    }

    /** 실행 순서와 관계없이 한 종류의 종료만 유효하고, DB의 상태가 응답과 같아야 한다. 완료는 취소로 넘어갈 수 있다. */
    @RepeatedTest(10)
    void 세_종료_처리를_동시에_호출해도_한_종류의_종료만_유효하다() throws Exception {
        long target = prepareSimpleReplacement();
        CountDownLatch start = new CountDownLatch(1);
        List<CompletableFuture<RequestResultView>> calls = Stream.<Supplier<RequestResultView>>of(
                () -> service.complete(request, FinalizationInput.NONE), () -> service.cancel(request),
                () -> service.fail(request, "오류")).map(call -> CompletableFuture.supplyAsync(() -> {
                    await(start);
                    try {
                        return call.get();
                    } catch (RequestAccessException e) {
                        return null;
                    }
                }, task -> Thread.ofPlatform().start(task))).toList();
        start.countDown();
        CompletableFuture.allOf(calls.toArray(CompletableFuture[]::new)).get(20, TimeUnit.SECONDS);

        List<RequestResultView> succeeded = calls.stream().map(CompletableFuture::join).filter(Objects::nonNull).toList();
        assertThat(succeeded).isNotEmpty();
        assertThat(succeeded.stream().map(RequestResultView::completion).distinct()).hasSize(1);
        assertThat(resultOf(target).get("purpose"))
                .isEqualTo(succeeded.getFirst().storage() == Storage.SAVED ? "new" : "old");
        assertThat(temporaryRows()).isZero();
    }

    private static void await(CountDownLatch latch) {
        try {
            assertThat(latch.await(5, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }
}
