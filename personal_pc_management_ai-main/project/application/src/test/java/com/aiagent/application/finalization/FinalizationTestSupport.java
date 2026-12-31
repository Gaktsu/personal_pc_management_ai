package com.aiagent.application.finalization;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

import com.aiagent.application.finalization.RequestResultView.TargetView;
import com.aiagent.application.repository.ConfirmedResultRepository;
import com.aiagent.application.repository.FinalizationQueryRepository;
import com.aiagent.application.repository.RequestCleanupRepository;
import com.aiagent.application.repository.RequestControlRepository;
import com.aiagent.core.repository.RequestRepository;
import com.aiagent.core.repository.TargetRepository;
import com.aiagent.core.testing.TestData;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

/** 확정 테스트의 사전 데이터. 테스트마다 다른 폴더(root) 아래에 대상을 만들어 서로 간섭하지 않게 한다. */
@SpringBootTest
@DirtiesContext // 임시 DB는 테스트 클래스마다 삭제되므로 다음 클래스가 이 컨텍스트를 재사용하지 않게 한다.
abstract class FinalizationTestSupport {

    static final String TIME = "2026-12-30T00:00:00.0000000Z";
    static final List<String> CONFIRMED_TABLES = List.of("target", "program", "program_metadata", "target_metadata",
            "analysis_result", "evidence", "analysis_evidence", "program_target", "program_target_role",
            "program_target_evidence", "relationship", "relationship_target", "relationship_evidence");

    @TempDir
    static Path tempDir;

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        registry.add("pc-agent.database.path", () -> tempDir.resolve("finalization.db"));
    }

    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate transaction;
    @Autowired FinalizationService service;
    @Autowired RequestControlRepository control;
    @Autowired RequestRepository requests;
    @Autowired FinalizationQueryRepository query;
    @Autowired TargetRepository targets;
    @Autowired FinalizationApplier applier;
    @MockitoSpyBean ConfirmedResultRepository results;
    @MockitoSpyBean RequestCleanupRepository cleanup;

    TestData data;
    String root;
    long request;
    long batch;

    @BeforeEach
    void createRequest() {
        data = new TestData(jdbc);
        root = "C:\\" + UUID.randomUUID();
        request = data.request();
        batch = data.batch(request);
    }

    /** 요청에 허용된 확정 폴더 */
    long confirmed(String path) {
        long id = confirmedOutside(path);
        data.allow(request, id);
        return id;
    }

    /** 이번 요청에 포함되지 않은 확정 폴더 */
    long confirmedOutside(String path) {
        return id("INSERT INTO target (name, type, registration_status, absolute_path, volume_id) VALUES ('t', 'DIRECTORY', 'CONFIRMED', ?, 'v')",
                root + path);
    }

    /** 이번 요청에서 새로 발견한 대상. 허용 목록에는 넣지 않는다. */
    long discovered(String path, String type, Long parentId) {
        return id("INSERT INTO target (parent_id, name, type, registration_status, created_request_id, absolute_path)"
                + " VALUES (?, 't', ?, 'PROVISIONAL', ?, ?)", parentId, type, request, root + path);
    }

    long provisional(String path, String type, Long parentId) {
        long id = discovered(path, type, parentId);
        data.allow(request, id);
        return id;
    }

    /** 확정 메타데이터. 지문은 hash에 -t(전체), -d(직속), -c(범위)를 붙인다. */
    void metadata(long target, String hash, long size) {
        jdbc.update("INSERT INTO target_metadata VALUES (?, NULL, 'GENERAL', ?, 0, ?, ?, ?, ?, 'COMPLETE')", target, TIME,
                hash + "-c", hash + "-t", size, hash + "-d");
    }

    void observe(long target, String hash, long size) {
        observe(target, hash + "-t", hash + "-d", hash + "-c", size);
    }

    void observe(long target, String treeHash, String directHash, String coverageHash, long size) {
        jdbc.update("INSERT INTO temp_target_metadata VALUES (?, ?, NULL, 'GENERAL', ?, 'COMPLETE', 0, ?, ?, ?, ?, 'SUCCESS',"
                + " 'NEW_OBSERVATION', 'v', 0, 0)", request, target, TIME, coverageHash, treeHash, size, directHash);
    }

    void observeFailure(long target) {
        jdbc.update("INSERT INTO temp_target_metadata VALUES (?, ?, NULL, 'GENERAL', ?, 'UNEXPECTED_MISSING', 0, NULL, NULL,"
                + " 3, NULL, 'FAILED', 'UNKNOWN', 'v', 0, 0)", request, target, TIME);
    }

    void observeDeleted(long target) {
        jdbc.update("INSERT INTO temp_target_metadata VALUES (?, ?, NULL, 'GENERAL', ?, 'COMPLETE', 0, NULL, NULL, NULL, NULL,"
                + " 'SUCCESS', 'DELETED_CONFIRMED', 'v', 0, 0)", request, target, TIME);
    }

    /** 대상을 출처로 하는 근거. 현재 관찰값의 지문을 수집 당시 지문으로 저장하므로 observe를 먼저 호출해야 한다. */
    long tempEvidence(Long target) {
        long evidence = id("INSERT INTO temp_evidence (request_id, type, source, content, collected_at, source_target_id)"
                + " VALUES (?, 'METADATA', 'new-source', 'c', ?, ?)", request, TIME, target);
        jdbc.update("UPDATE temp_evidence SET (source_metadata_hash, source_direct_hash, source_coverage_hash) ="
                + " (SELECT metadata_hash, direct_metadata_hash, coverage_hash FROM temp_target_metadata"
                + " WHERE request_id = ? AND target_id = ?) WHERE id = ?", request, target, evidence);
        return evidence;
    }

    /** 임시 관계를 출처로 하는 근거 */
    long tempRelationshipEvidence(long tempRelationship) {
        return id("INSERT INTO temp_evidence (request_id, type, source, content, collected_at, source_temp_relationship_id)"
                + " VALUES (?, 'RELATIONSHIP', 'rel', 'c', ?, ?)", request, TIME, tempRelationship);
    }

    long tempRelationship(String key, String reasoning, long target, Long evidence, Long tempEvidence) {
        long id = id("INSERT INTO temp_relationship (request_id, relationship_type, reasoning, grouping_revision, review_status,"
                + " relationship_key, submission_id, batch_id) VALUES (?, 'example', ?, 0, 'VALID', ?, ?, ?)", request, reasoning,
                key + root, key, batch);
        jdbc.update("INSERT INTO temp_relationship_target VALUES (?, ?, ?, 'OWNER')", request, id, target);
        jdbc.update("INSERT INTO temp_relationship_evidence (request_id, relationship_id, evidence_id, temp_evidence_id)"
                + " VALUES (?, ?, ?, ?)", request, id, evidence, tempEvidence);
        return id;
    }

    /** 대상 자신을 근거로 하는 확정 관계. 이유는 'old'이다. */
    long confirmedRelationship(String key, long target) {
        long id = id("INSERT INTO relationship (relationship_key, relationship_type, reasoning, validity_status)"
                + " VALUES (?, 'example', 'old', 'VALID')", key + root);
        jdbc.update("INSERT INTO relationship_target VALUES (?, ?, 'OWNER')", id, target);
        jdbc.update("INSERT INTO relationship_evidence VALUES (?, ?)", id, data.confirmedEvidence(target));
        return id;
    }

    /** 확정 관계를 출처로 하는 확정 근거 */
    long relationshipEvidence(long relationship) {
        return id("INSERT INTO evidence (type, source, content, source_relationship_id, collected_at, validity_status)"
                + " VALUES ('RELATIONSHIP', 's', 'c', ?, ?, 'VALID')", relationship, TIME);
    }

    /** 분석을 마친 임시 결과. 지문은 observe와 같은 규칙으로 저장하고, 대상 자신을 출처로 하는 근거를 연결한다. */
    long judge(long target, String decision, String hash) {
        long result = judgeWithoutEvidence(target, decision, hash);
        linkResult(result, null, tempEvidence(target));
        return result;
    }

    long judgeWithoutEvidence(long target, String decision, String hash) {
        assign(target, "COMPLETED");
        return id("INSERT INTO temp_analysis_result (purpose, decision_status, confirmed_facts, inference, analysis_scope,"
                + " analyzed_at, review_status, analyzed_metadata_hash, analyzed_direct_hash, analyzed_coverage_hash,"
                + " estimated_reclaimable_bytes, submission_id, batch_id, request_id, target_id)"
                + " VALUES ('new', ?, 'f', 'i', 's', ?, 'PENDING_VALIDATION', ?, ?, ?, 999999, ?, ?, ?, ?)", decision, TIME,
                hash + "-t", hash + "-d", hash + "-c", "result-" + target, batch, request, target);
    }

    void assign(long target, String status) {
        jdbc.update("INSERT INTO analysis_batch_target VALUES (?, ?, ?)", request, batch, target);
        jdbc.update("UPDATE request_target SET analysis_status = ? WHERE request_id = ? AND target_id = ?", status, request, target);
    }

    void linkResult(long tempResult, Long evidence, Long tempEvidence) {
        jdbc.update("INSERT INTO temp_analysis_evidence (request_id, temp_analysis_result_id, evidence_id, temp_evidence_id)"
                + " VALUES (?, ?, ?, ?)", request, tempResult, evidence, tempEvidence);
    }

    /** 기존 확정 판단 */
    long previous(long target, String decision, String hash, long... evidence) {
        long result = id("INSERT INTO analysis_result (target_id, purpose, decision_status, confirmed_facts, inference,"
                + " analysis_scope, analyzed_at, analyzed_metadata_hash, analyzed_direct_hash, analyzed_coverage_hash,"
                + " validity_status, last_validated_metadata_hash, last_validated_direct_hash, last_validated_coverage_hash,"
                + " last_validated_at, estimated_reclaimable_bytes)"
                + " VALUES (?, 'old', ?, 'f', 'i', 's', '2026-01-01T00:00:00Z', 'old-t', 'old-d', 'old-c', 'VALID', ?, ?, ?,"
                + " '2026-01-01T00:00:00Z', 1)", target, decision, hash + "-t", hash + "-d", hash + "-c");
        for (long id : evidence) {
            jdbc.update("INSERT INTO analysis_evidence VALUES (?, ?)", result, id);
        }
        return result;
    }

    void previousMember(long program, long target, long... evidence) {
        jdbc.update("INSERT INTO program_target VALUES (?, ?, 'old', 'VALID')", program, target);
        for (long id : evidence) {
            jdbc.update("INSERT INTO program_target_evidence VALUES (?, ?, ?)", program, target, id);
        }
    }

    long group(long program, String role, long... targets) {
        long group = id("INSERT INTO temp_group (request_id, program_id, reasoning, grouping_revision, review_status,"
                + " submission_id, batch_id) VALUES (?, ?, 'new', 0, 'VALID', ?, ?)", request, program, "group-" + program, batch);
        for (long target : targets) {
            jdbc.update("INSERT INTO temp_group_target VALUES (0, ?, ?, ?)", request, group, target);
            jdbc.update("INSERT INTO temp_group_target_role VALUES (?, ?, ?, ?)", request, group, target, role);
        }
        jdbc.update("INSERT INTO temp_group_evidence (request_id, temp_group_id, temp_evidence_id) VALUES (?, ?, ?)", request,
                group, tempEvidence(targets[0]));
        return group;
    }

    long report(List<Long> groups, long... ungrouped) {
        long report = id("INSERT INTO temp_grouping_report (request_id, submitted_at, grouping_revision, validation_status,"
                + " submission_id, batch_id) VALUES (?, ?, 0, 'PENDING', 'report', ?)", request, TIME, batch);
        for (long target : ungrouped) {
            jdbc.update("INSERT INTO temp_grouping_report_target VALUES (1, ?, ?, ?)", request, report, target);
        }
        for (long group : groups) {
            jdbc.update("INSERT INTO temp_grouping_report_group VALUES (?, ?, ?)", request, report, group);
            jdbc.update("INSERT OR IGNORE INTO temp_grouping_report_target SELECT 0, request_id, ?, target_id"
                    + " FROM temp_group_target WHERE temp_group_id = ?", report, group);
        }
        return report;
    }

    Map<String, Object> resultOf(long target) {
        return jdbc.queryForMap("SELECT * FROM analysis_result WHERE target_id = ?", target);
    }

    Map<String, List<Map<String, Object>>> snapshot(List<String> tables) {
        Map<String, List<Map<String, Object>>> rows = new LinkedHashMap<>();
        transaction.executeWithoutResult(status -> tables.forEach(
                table -> rows.put(table, jdbc.queryForList("SELECT * FROM " + table + " ORDER BY rowid"))));
        return rows;
    }

    /** 요청과 연결된 모든 행의 수. 임시 테이블 전체와 미승격 식별자를 센다. */
    long temporaryRows() {
        long rows = data.count("analysis_request", "id = ?", request)
                + data.count("target", "created_request_id = ? OR registration_status = 'RETIRING'", request)
                + data.count("program", "created_request_id = ?", request);
        for (String table : jdbc.queryForList("SELECT m.name FROM sqlite_master m JOIN pragma_table_info(m.name) c"
                + " WHERE m.type = 'table' AND c.name = 'request_id'", String.class)) {
            rows += data.count(table, "request_id = ?", request);
        }
        return rows;
    }

    /** 첫 번째 트랜잭션이 커밋된 직후, 두 번째 트랜잭션의 잠금 직전에 작업을 실행하는 서비스를 만든다. */
    FinalizationService interruptedBy(Runnable action) {
        AtomicBoolean done = new AtomicBoolean();
        return new FinalizationService(new TransactionTemplate(transaction.getTransactionManager()) {
            @Override
            public void executeWithoutResult(Consumer<TransactionStatus> work) {
                if (done.compareAndSet(false, true)) {
                    action.run();
                }
                super.executeWithoutResult(work);
            }
        }, control, requests, query, targets, applier, cleanup);
    }

    /** 기존 판단 하나를 새 판단으로 교체하는 요청 */
    long prepareSimpleReplacement() {
        long target = confirmed("\\simple");
        metadata(target, "old", 5);
        previous(target, "NOT_CANDIDATE", "old", data.confirmedEvidence(target));
        observe(target, "new", 50);
        judge(target, "CANDIDATE", "new");
        report(List.of(), target);
        return target;
    }

    static TargetView view(RequestResultView view, long target) {
        return view.targets().stream().filter(t -> t.targetId() == target).findFirst().orElseThrow();
    }

    long id(String insert, Object... args) {
        return jdbc.queryForObject(insert + " RETURNING id", Long.class, args);
    }
}
