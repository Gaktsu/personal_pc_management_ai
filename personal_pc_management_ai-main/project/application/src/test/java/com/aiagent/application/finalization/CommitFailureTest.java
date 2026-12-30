package com.aiagent.application.finalization;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Map;

import com.aiagent.application.finalization.RequestResultView.Completion;
import com.aiagent.application.finalization.RequestResultView.Storage;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;

/** 다른 연결이 읽고 있어 COMMIT 자체가 SQLITE_BUSY로 실패하는 상황을 실제 DB에서 일으킨다. */
@TestPropertySource(properties = "pc-agent.database.busy-timeout-ms=1500")
class CommitFailureTest extends FinalizationTestSupport {

    /** COMMIT의 대기(1.5초)가 끝난 뒤, 연결 정리 과정의 대기가 끝나기 전에 읽기를 마친다. */
    private static final long READ_MILLIS = 2300;

    @Autowired AbstractPlatformTransactionManager transactionManager;

    private Thread reader;

    @AfterEach
    void restoreSetting() {
        transactionManager.setRollbackOnCommitFailure(true);
    }

    @Test
    void 커밋에_실패하면_확정하지_않고_다시_정리할_수_있다() throws Exception {
        assertThat(transactionManager.isRollbackOnCommitFailure()).as("application.yml 설정").isTrue();
        prepareSimpleReplacement();
        blockCommitWithReader();
        Map<String, List<Map<String, Object>>> before = snapshot(CONFIRMED_TABLES);

        RequestResultView view = service.complete(request, FinalizationInput.NONE);
        reader.join();

        assertThat(view.storage()).isEqualTo(Storage.SAVE_FAILED);
        assertThat(snapshot(CONFIRMED_TABLES)).isEqualTo(before);
        assertThat(data.count("temp_analysis_result", "request_id = ?", request)).isEqualTo(1);
        assertThat(jdbc.queryForMap("SELECT status, end_type FROM analysis_request WHERE id = ?", request))
                .containsEntry("status", "ENDED").containsEntry("end_type", "COMPLETE");

        doAnswer(call -> call.callRealMethod()).when(cleanup).deleteRequestRow(anyLong());
        RequestResultView recovered = service.fail(request, "저장 실패");

        assertThat(recovered.completion()).isEqualTo(Completion.FAILED);
        assertThat(recovered.temporaryDataCleaned()).isTrue();
        assertThat(temporaryRows()).isZero();
        assertThat(snapshot(CONFIRMED_TABLES)).isEqualTo(before);
    }

    /**
     * 설정이 없으면 실패로 보고한 변경이 저장된다는 것을 보여 주는 대조 테스트.
     * 드라이버나 Spring이 바뀌어 이 테스트가 실패하면 설정이 계속 필요한지 다시 확인한다.
     */
    @Test
    void 롤백_설정이_없으면_실패로_보고한_변경이_저장된다() throws Exception {
        transactionManager.setRollbackOnCommitFailure(false);
        long target = prepareSimpleReplacement();
        blockCommitWithReader();

        RequestResultView view = service.complete(request, FinalizationInput.NONE);
        reader.join();

        assertThat(view.storage()).isEqualTo(Storage.SAVE_FAILED);
        assertThat(resultOf(target).get("purpose")).isEqualTo("new");
        assertThat(data.count("analysis_request", "id = ?", request)).isZero();
    }

    /** 확정의 마지막 SQL 직후에 다른 연결이 읽기를 시작해, 쓰기는 모두 성공하고 COMMIT만 실패하게 한다. */
    private void blockCommitWithReader() {
        confirmedOutside("\\reader1");
        confirmedOutside("\\reader2");
        doAnswer(call -> {
            call.callRealMethod();
            Connection connection = jdbc.getDataSource().getConnection();
            Statement statement = connection.createStatement();
            ResultSet rows = statement.executeQuery("SELECT id FROM target");
            assertThat(rows.next()).isTrue();
            reader = Thread.ofPlatform().start(() -> {
                try (connection; statement; rows) {
                    Thread.sleep(READ_MILLIS);
                } catch (SQLException | InterruptedException e) {
                    throw new IllegalStateException(e);
                }
            });
            return null;
        }).when(cleanup).deleteRequestRow(anyLong());
    }
}
