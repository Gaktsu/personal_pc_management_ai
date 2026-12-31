package com.aiagent.core.testing;

import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;

/** Repository 테스트의 사전 데이터. 검증 대상 Repository에 의존하지 않도록 SQL로 직접 넣는다. */
public final class TestData {

    private final JdbcTemplate jdbc;

    public TestData(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public long request() {
        return id("INSERT INTO analysis_request (root_path, min_size_bytes, status, started_at, settings,"
                + " grouping_revision, regroup_count, collection_status)"
                + " VALUES ('C:\\', 0, 'ANALYZING', '2026-12-30T00:00:00Z', '{}', 0, 0, 'COMPLETED')");
    }

    public long confirmedTarget() {
        return id("INSERT INTO target (name, type, registration_status, absolute_path)"
                + " VALUES ('t', 'DIRECTORY', 'CONFIRMED', ?)", "C:\\" + UUID.randomUUID());
    }

    public long provisionalTarget(long requestId) {
        return id("INSERT INTO target (name, type, registration_status, created_request_id, absolute_path)"
                + " VALUES ('t', 'DIRECTORY', 'PROVISIONAL', ?, ?)", requestId, "C:\\" + UUID.randomUUID());
    }

    public long confirmedProgram() {
        return id("INSERT INTO program (name, registration_status) VALUES ('p', 'CONFIRMED')");
    }

    public long provisionalProgram(long requestId) {
        return id("INSERT INTO program (name, created_request_id, registration_status) VALUES ('p', ?, 'PROVISIONAL')",
                requestId);
    }

    public void allow(long requestId, long... targetIds) {
        for (long targetId : targetIds) {
            jdbc.update("INSERT INTO request_target VALUES (?, ?, 'INITIAL', 'PENDING', 0, NULL)", requestId, targetId);
        }
    }

    /** 대상을 요청에 허용하고 새 묶음에 배정한다. */
    public long batch(long requestId, long... targetIds) {
        long batchId = id("INSERT INTO analysis_batch (request_id, stage, batch_order, status)"
                + " SELECT ?1, 'BATCH_ANALYSIS', count(*), 'RUNNING' FROM analysis_batch WHERE request_id = ?1", requestId);
        for (long targetId : targetIds) {
            jdbc.update("INSERT INTO analysis_batch_target VALUES (?, ?, ?)", requestId, batchId, targetId);
        }
        return batchId;
    }

    /** 실행 중인 묶음을 끝내고 다음 단계의 세션을 시작한다. */
    public long nextStage(long requestId, String requestStatus, String batchStage, long... targetIds) {
        jdbc.update("UPDATE analysis_batch SET status = 'SUCCEEDED' WHERE request_id = ?", requestId);
        jdbc.update("UPDATE analysis_request SET status = ? WHERE id = ?", requestStatus, requestId);
        long batchId = batch(requestId, targetIds);
        jdbc.update("UPDATE analysis_batch SET stage = ? WHERE id = ?", batchStage, batchId);
        return batchId;
    }

    /** 요청, 단계, 묶음, 대상마다 같은 조회 한도를 설정한다. 제출, 잘못된 입력, 범위 확장의 한도는 넉넉하게 둔다. */
    public void limits(long requestId, long queries) {
        jdbc.update("INSERT INTO request_budget (request_id, budget_type, limit_value, used_value, scope_type, scope_id)"
                + " VALUES (?1, 'QUERY', ?2, 0, 'REQUEST', CAST(?1 AS TEXT)), (?1, 'QUERY', ?2, 0, 'STAGE', 'BATCH_ANALYSIS'),"
                + " (?1, 'QUERY', ?2, 0, 'BATCH', '*'), (?1, 'QUERY', ?2, 0, 'TARGET', '*'),"
                + " (?1, 'INVALID_INPUT', 100, 0, 'BATCH', '*'), (?1, 'INVALID_SUBMISSION', 100, 0, 'BATCH', '*'),"
                + " (?1, 'REJECTED_SEARCH', 100, 0, 'BATCH', '*'),"
                + " (?1, 'EXPANSION', 100, 0, 'REQUEST', CAST(?1 AS TEXT))", requestId, queries);
        for (String stage : new String[] {"GROUPING", "REANALYSIS"}) {
            jdbc.update("INSERT INTO request_budget VALUES (?, 'QUERY', ?, 0, 'STAGE', ?)", requestId, queries, stage);
        }
        jdbc.update("INSERT INTO request_budget (request_id, budget_type, limit_value, used_value, scope_type, scope_id)"
                + " SELECT request_id, 'SUBMIT', 100, 0, scope_type, scope_id FROM request_budget"
                + " WHERE request_id = ? AND budget_type = 'QUERY'", requestId);
    }

    public long confirmedEvidence(Long sourceTargetId) {
        return id("INSERT INTO evidence (type, source, content, source_target_id, collected_at, validity_status)"
                + " VALUES ('METADATA', 's', 'c', ?, '2026-12-30T00:00:00Z', 'VALID')", sourceTargetId);
    }

    public long confirmedRelationship(long targetId) {
        long id = id("INSERT INTO relationship (relationship_key, relationship_type, reasoning, validity_status)"
                + " VALUES (?, 'example', 'r', 'VALID')", UUID.randomUUID().toString());
        jdbc.update("INSERT INTO relationship_target VALUES (?, ?, 'OWNER')", id, targetId);
        return id;
    }

    public long count(String table, String where, Object... args) {
        return jdbc.queryForObject("SELECT count(*) FROM " + table + " WHERE " + where, Long.class, args);
    }

    private long id(String insert, Object... args) {
        return jdbc.queryForObject(insert + " RETURNING id", Long.class, args);
    }
}
