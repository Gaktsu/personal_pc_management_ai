-- PC 정리 에이전트 초기 스키마 (DB 상세설계 v0.4)
--
-- * 모든 테이블은 STRICT이다. 일반 테이블은 INTEGER 컬럼에 문자열을 허용하고,
--   SQLite에서 문자열은 항상 숫자보다 크므로 CHECK (x >= 0)도 통과해 버린다.
-- * AUTOINCREMENT는 식별자 재사용이 금지되는 테이블에만 적용한다: 장기 참조되는 확정/식별자 영역,
--   요청·묶음, 그리고 제출 도구가 외부로 반환하는 임시 ID. 내부 연결용 ID(temp_*_evidence)에는 적용하지 않는다.
-- * ON DELETE는 설계 6.4 FK 매트릭스를 따른다.
-- * 시각은 UTC ISO-8601 TEXT이다.

-- ---------------------------------------------------------------------------
-- 요청
-- ---------------------------------------------------------------------------

CREATE TABLE analysis_request (
    id                INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT,
    root_path         TEXT    NOT NULL,
    min_size_bytes    INTEGER NOT NULL CHECK (min_size_bytes >= 0),
    status            TEXT    NOT NULL CHECK (status IN ('COLLECTING', 'ANALYZING', 'GROUPING', 'REANALYZING', 'ENDED')),
    started_at        TEXT    NOT NULL,
    settings          TEXT    NOT NULL,
    grouping_revision INTEGER NOT NULL CHECK (grouping_revision >= 0),
    regroup_count     INTEGER NOT NULL CHECK (regroup_count >= 0)
) STRICT;

-- ---------------------------------------------------------------------------
-- 식별자 영역
-- ---------------------------------------------------------------------------

CREATE TABLE target (
    id                  INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT,
    parent_id           INTEGER REFERENCES target (id) ON DELETE SET NULL,
    name                TEXT    NOT NULL,
    type                TEXT    NOT NULL CHECK (type IN ('FILE', 'DIRECTORY')),
    registration_status TEXT    NOT NULL CHECK (registration_status IN ('PROVISIONAL', 'CONFIRMED', 'RETIRING')),
    created_request_id  INTEGER REFERENCES analysis_request (id) ON DELETE RESTRICT,
    absolute_path       TEXT    NOT NULL,
    CONSTRAINT ck_target_owner_request
        CHECK ((registration_status = 'PROVISIONAL') = (created_request_id IS NOT NULL))
) STRICT;

CREATE INDEX ix_target_parent ON target (parent_id);
CREATE UNIQUE INDEX ux_target_confirmed_path ON target (absolute_path)
    WHERE registration_status = 'CONFIRMED';
CREATE UNIQUE INDEX ux_target_provisional_path ON target (created_request_id, absolute_path)
    WHERE registration_status = 'PROVISIONAL';

CREATE TABLE program (
    id                  INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT,
    name                TEXT    NOT NULL,
    created_request_id  INTEGER REFERENCES analysis_request (id) ON DELETE RESTRICT,
    registration_status TEXT    NOT NULL CHECK (registration_status IN ('PROVISIONAL', 'CONFIRMED')),
    CONSTRAINT ck_program_owner_request
        CHECK ((registration_status = 'PROVISIONAL') = (created_request_id IS NOT NULL))
) STRICT;

-- ---------------------------------------------------------------------------
-- 확정 데이터
-- ---------------------------------------------------------------------------

CREATE TABLE program_metadata (
    program_id          INTEGER NOT NULL PRIMARY KEY REFERENCES program (id) ON DELETE RESTRICT,
    version             TEXT,
    install_location    TEXT,
    installation_status TEXT    NOT NULL CHECK (installation_status IN ('INSTALLED', 'REMOVED_CONFIRMED', 'UNKNOWN')),
    collected_at        TEXT    NOT NULL
) STRICT;

CREATE TABLE target_metadata (
    target_id                INTEGER NOT NULL PRIMARY KEY REFERENCES target (id) ON DELETE RESTRICT,
    modified_at              TEXT,
    protection_status        TEXT    NOT NULL CHECK (protection_status IN ('PROTECTED', 'GENERAL', 'UNKNOWN')),
    collected_at             TEXT    NOT NULL,
    excluded_protected_count INTEGER NOT NULL CHECK (excluded_protected_count >= 0),
    coverage_hash            TEXT,
    metadata_hash            TEXT,
    size_bytes               INTEGER CHECK (size_bytes >= 0),
    direct_metadata_hash     TEXT,
    coverage_status          TEXT    NOT NULL CHECK (coverage_status IN ('COMPLETE', 'PROTECTED_EXCLUDED'))
) STRICT;

CREATE TABLE analysis_result (
    id                           INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT,
    target_id                    INTEGER NOT NULL UNIQUE REFERENCES target (id) ON DELETE RESTRICT,
    purpose                      TEXT    NOT NULL,
    decision_status              TEXT    NOT NULL CHECK (decision_status IN ('CANDIDATE', 'NOT_CANDIDATE', 'ON_HOLD', 'PROGRAM_REMOVAL_ONLY')),
    confirmed_facts              TEXT    NOT NULL,
    inference                    TEXT    NOT NULL,
    analysis_scope               TEXT    NOT NULL,
    analyzed_at                  TEXT    NOT NULL,
    analyzed_metadata_hash       TEXT,
    analyzed_direct_hash         TEXT,
    analyzed_coverage_hash       TEXT,
    validity_status              TEXT    NOT NULL CHECK (validity_status IN ('VALID', 'NEEDS_REVIEW', 'EVIDENCE_UNVERIFIED')),
    last_validated_metadata_hash TEXT,
    last_validated_direct_hash   TEXT,
    last_validated_coverage_hash TEXT,
    last_validated_at            TEXT,
    estimated_reclaimable_bytes  INTEGER CHECK (estimated_reclaimable_bytes >= 0)
) STRICT;

-- relationship_type의 코드 목록은 설계에서 정해지지 않아 빈 값만 차단한다.
CREATE TABLE relationship (
    id                INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT,
    relationship_key  TEXT    NOT NULL UNIQUE,
    relationship_type TEXT    NOT NULL CHECK (trim(relationship_type) <> ''),
    reasoning         TEXT    NOT NULL,
    validity_status   TEXT    NOT NULL CHECK (validity_status IN ('VALID', 'NEEDS_REVIEW', 'UNVERIFIED'))
) STRICT;

CREATE TABLE evidence (
    id                     INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT,
    type                   TEXT    NOT NULL CHECK (type IN ('METADATA', 'INSTALLED_PROGRAM', 'RELATED_PATH', 'EXTERNAL_SEARCH', 'RELATIONSHIP')),
    source                 TEXT    NOT NULL,
    content                TEXT    NOT NULL,
    source_target_id       INTEGER REFERENCES target (id) ON DELETE SET NULL,
    source_program_id      INTEGER REFERENCES program (id) ON DELETE SET NULL,
    content_hash           TEXT,
    collected_at           TEXT    NOT NULL,
    validity_status        TEXT    NOT NULL CHECK (validity_status IN ('VALID', 'CHANGED', 'UNVERIFIED')),
    source_relationship_id INTEGER REFERENCES relationship (id) ON DELETE SET NULL
) STRICT;

CREATE INDEX ix_evidence_source_target ON evidence (source_target_id);
CREATE INDEX ix_evidence_source_program ON evidence (source_program_id);
CREATE INDEX ix_evidence_source_relationship ON evidence (source_relationship_id);

CREATE TABLE analysis_evidence (
    analysis_result_id INTEGER NOT NULL REFERENCES analysis_result (id) ON DELETE RESTRICT,
    evidence_id        INTEGER NOT NULL REFERENCES evidence (id) ON DELETE RESTRICT,
    PRIMARY KEY (analysis_result_id, evidence_id)
) STRICT;

CREATE INDEX ix_analysis_evidence_evidence ON analysis_evidence (evidence_id);

CREATE TABLE program_target (
    program_id      INTEGER NOT NULL REFERENCES program (id) ON DELETE RESTRICT,
    target_id       INTEGER NOT NULL REFERENCES target (id) ON DELETE RESTRICT,
    reasoning       TEXT    NOT NULL,
    validity_status TEXT    NOT NULL CHECK (validity_status IN ('VALID', 'NEEDS_REVIEW', 'UNVERIFIED')),
    PRIMARY KEY (program_id, target_id)
) STRICT;

CREATE INDEX ix_program_target_target ON program_target (target_id);

CREATE TABLE program_target_role (
    program_id        INTEGER NOT NULL,
    target_id         INTEGER NOT NULL,
    relationship_type TEXT    NOT NULL CHECK (relationship_type IN ('MAIN', 'CACHE', 'CONFIG', 'SHARED')),
    PRIMARY KEY (program_id, target_id, relationship_type),
    FOREIGN KEY (program_id, target_id) REFERENCES program_target (program_id, target_id) ON DELETE RESTRICT
) STRICT;

CREATE TABLE program_target_evidence (
    program_id  INTEGER NOT NULL,
    target_id   INTEGER NOT NULL,
    evidence_id INTEGER NOT NULL REFERENCES evidence (id) ON DELETE RESTRICT,
    PRIMARY KEY (program_id, target_id, evidence_id),
    FOREIGN KEY (program_id, target_id) REFERENCES program_target (program_id, target_id) ON DELETE RESTRICT
) STRICT;

CREATE INDEX ix_program_target_evidence_evidence ON program_target_evidence (evidence_id);

CREATE TABLE relationship_target (
    relationship_id INTEGER NOT NULL REFERENCES relationship (id) ON DELETE RESTRICT,
    target_id       INTEGER NOT NULL REFERENCES target (id) ON DELETE RESTRICT,
    role            TEXT    NOT NULL,
    PRIMARY KEY (relationship_id, target_id, role)
) STRICT;

CREATE INDEX ix_relationship_target_target ON relationship_target (target_id);

CREATE TABLE relationship_evidence (
    relationship_id INTEGER NOT NULL REFERENCES relationship (id) ON DELETE RESTRICT,
    evidence_id     INTEGER NOT NULL REFERENCES evidence (id) ON DELETE RESTRICT,
    PRIMARY KEY (relationship_id, evidence_id)
) STRICT;

CREATE INDEX ix_relationship_evidence_evidence ON relationship_evidence (evidence_id);

-- ---------------------------------------------------------------------------
-- 요청 및 임시 데이터
-- ---------------------------------------------------------------------------

CREATE TABLE request_target (
    request_id          INTEGER NOT NULL REFERENCES analysis_request (id) ON DELETE CASCADE,
    target_id           INTEGER NOT NULL REFERENCES target (id) ON DELETE RESTRICT,
    scope_type          TEXT    NOT NULL CHECK (scope_type IN ('INITIAL', 'APPROVED_EXPANSION')),
    analysis_status     TEXT    NOT NULL CHECK (analysis_status IN ('PENDING', 'ANALYZING', 'COMPLETED', 'PARTIALLY_MISSING', 'NOT_ANALYZED')),
    reanalysis_required INTEGER NOT NULL CHECK (reanalysis_required IN (0, 1)),
    failure_reason      TEXT,
    PRIMARY KEY (request_id, target_id)
) STRICT;

CREATE TABLE request_budget (
    request_id  INTEGER NOT NULL REFERENCES analysis_request (id) ON DELETE CASCADE,
    budget_type TEXT    NOT NULL,
    limit_value INTEGER NOT NULL CHECK (limit_value >= 0),
    used_value  INTEGER NOT NULL CHECK (used_value >= 0),
    scope_type  TEXT    NOT NULL CHECK (scope_type IN ('REQUEST', 'STAGE', 'BATCH', 'TARGET')),
    scope_id    TEXT    NOT NULL,
    PRIMARY KEY (request_id, scope_type, scope_id, budget_type)
) STRICT;

CREATE TABLE submission_receipt (
    request_id    INTEGER NOT NULL REFERENCES analysis_request (id) ON DELETE CASCADE,
    submission_id TEXT    NOT NULL,
    tool_type     TEXT    NOT NULL,
    payload_hash  TEXT    NOT NULL,
    result_ref    TEXT    NOT NULL,
    PRIMARY KEY (request_id, submission_id)
) STRICT;

CREATE TABLE analysis_batch (
    id             INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT,
    request_id     INTEGER NOT NULL REFERENCES analysis_request (id) ON DELETE CASCADE,
    stage          TEXT    NOT NULL CHECK (stage IN ('BATCH_ANALYSIS', 'GROUPING', 'REANALYSIS')),
    batch_order    INTEGER NOT NULL CHECK (batch_order >= 0),
    status         TEXT    NOT NULL CHECK (status IN ('PENDING', 'RUNNING', 'SUCCEEDED', 'FAILED', 'ABORTED')),
    started_at     TEXT,
    ended_at       TEXT,
    failure_reason TEXT,
    UNIQUE (request_id, id),
    UNIQUE (request_id, stage, batch_order)
) STRICT;

CREATE TABLE analysis_batch_target (
    request_id INTEGER NOT NULL,
    batch_id   INTEGER NOT NULL,
    target_id  INTEGER NOT NULL,
    PRIMARY KEY (request_id, batch_id, target_id),
    FOREIGN KEY (request_id, batch_id) REFERENCES analysis_batch (request_id, id) ON DELETE CASCADE,
    FOREIGN KEY (request_id, target_id) REFERENCES request_target (request_id, target_id) ON DELETE CASCADE
) STRICT;

CREATE TABLE temp_target_metadata (
    request_id               INTEGER NOT NULL,
    target_id                INTEGER NOT NULL,
    modified_at              TEXT,
    protection_status        TEXT    NOT NULL CHECK (protection_status IN ('PROTECTED', 'GENERAL', 'UNKNOWN')),
    collected_at             TEXT,
    coverage_status          TEXT    NOT NULL CHECK (coverage_status IN ('COMPLETE', 'PROTECTED_EXCLUDED', 'UNEXPECTED_MISSING', 'UNOBSERVED')),
    excluded_protected_count INTEGER NOT NULL CHECK (excluded_protected_count >= 0),
    coverage_hash            TEXT,
    metadata_hash            TEXT,
    size_bytes               INTEGER CHECK (size_bytes >= 0),
    direct_metadata_hash     TEXT,
    scan_status              TEXT    NOT NULL CHECK (scan_status IN ('SUCCESS', 'PARTIAL_SUCCESS', 'FAILED', 'NOT_SCANNED')),
    change_status            TEXT    NOT NULL CHECK (change_status IN ('NEW_OBSERVATION', 'CHANGED', 'UNCHANGED', 'DELETED_CONFIRMED', 'UNKNOWN')),
    PRIMARY KEY (request_id, target_id),
    FOREIGN KEY (request_id, target_id) REFERENCES request_target (request_id, target_id) ON DELETE CASCADE,
    CONSTRAINT ck_temp_target_metadata_scan_coverage CHECK (
        (scan_status = 'SUCCESS' AND coverage_status IN ('COMPLETE', 'PROTECTED_EXCLUDED'))
        OR (scan_status IN ('PARTIAL_SUCCESS', 'FAILED') AND coverage_status = 'UNEXPECTED_MISSING')
        OR (scan_status = 'NOT_SCANNED' AND coverage_status = 'UNOBSERVED')
    ),
    -- 불완전한 탐색은 동일 또는 삭제로 판단하지 않는다 (설계 5.1).
    CONSTRAINT ck_temp_target_metadata_incomplete_scan
        CHECK (scan_status = 'SUCCESS' OR change_status NOT IN ('UNCHANGED', 'DELETED_CONFIRMED')),
    CONSTRAINT ck_temp_target_metadata_deleted CHECK (
        change_status <> 'DELETED_CONFIRMED'
        OR (size_bytes IS NULL AND metadata_hash IS NULL AND direct_metadata_hash IS NULL AND coverage_hash IS NULL)
    )
) STRICT;

CREATE TABLE temp_program_observation (
    request_id          INTEGER NOT NULL REFERENCES analysis_request (id) ON DELETE CASCADE,
    program_id          INTEGER NOT NULL REFERENCES program (id) ON DELETE RESTRICT,
    version             TEXT,
    install_location    TEXT,
    installation_status TEXT    NOT NULL CHECK (installation_status IN ('INSTALLED', 'REMOVED_CONFIRMED', 'UNKNOWN')),
    collected_at        TEXT,
    PRIMARY KEY (request_id, program_id)
) STRICT;

CREATE TABLE temp_analysis_result (
    id                          INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT,
    purpose                     TEXT    NOT NULL,
    decision_status             TEXT    NOT NULL CHECK (decision_status IN ('CANDIDATE', 'NOT_CANDIDATE', 'ON_HOLD', 'PROGRAM_REMOVAL_ONLY')),
    confirmed_facts             TEXT    NOT NULL,
    inference                   TEXT    NOT NULL,
    analysis_scope              TEXT    NOT NULL,
    analyzed_at                 TEXT    NOT NULL,
    review_status               TEXT    NOT NULL CHECK (review_status IN ('PENDING_VALIDATION', 'VALID', 'NEEDS_REVIEW')),
    analyzed_metadata_hash      TEXT,
    analyzed_direct_hash        TEXT,
    analyzed_coverage_hash      TEXT,
    estimated_reclaimable_bytes INTEGER CHECK (estimated_reclaimable_bytes >= 0),
    submission_id               TEXT    NOT NULL,
    batch_id                    INTEGER NOT NULL,
    request_id                  INTEGER NOT NULL,
    target_id                   INTEGER NOT NULL,
    UNIQUE (request_id, target_id),
    UNIQUE (request_id, id),
    UNIQUE (request_id, submission_id),
    FOREIGN KEY (request_id, target_id) REFERENCES request_target (request_id, target_id) ON DELETE CASCADE,
    FOREIGN KEY (request_id, batch_id, target_id)
        REFERENCES analysis_batch_target (request_id, batch_id, target_id) ON DELETE CASCADE
) STRICT;

CREATE TABLE temp_relationship (
    id                INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT,
    request_id        INTEGER NOT NULL REFERENCES analysis_request (id) ON DELETE CASCADE,
    relationship_type TEXT    NOT NULL CHECK (trim(relationship_type) <> ''),
    reasoning         TEXT    NOT NULL,
    grouping_revision INTEGER NOT NULL CHECK (grouping_revision >= 0),
    review_status     TEXT    NOT NULL CHECK (review_status IN ('VALID', 'NEEDS_REVIEW', 'SUPERSEDED')),
    relationship_key  TEXT    NOT NULL,
    submission_id     TEXT    NOT NULL,
    batch_id          INTEGER NOT NULL,
    UNIQUE (request_id, id),
    UNIQUE (request_id, relationship_key, grouping_revision),
    UNIQUE (request_id, submission_id),
    FOREIGN KEY (request_id, batch_id) REFERENCES analysis_batch (request_id, id) ON DELETE CASCADE
) STRICT;

CREATE TABLE temp_relationship_target (
    request_id      INTEGER NOT NULL,
    relationship_id INTEGER NOT NULL,
    target_id       INTEGER NOT NULL,
    role            TEXT    NOT NULL,
    PRIMARY KEY (request_id, relationship_id, target_id, role),
    FOREIGN KEY (request_id, relationship_id) REFERENCES temp_relationship (request_id, id) ON DELETE CASCADE,
    FOREIGN KEY (request_id, target_id) REFERENCES request_target (request_id, target_id) ON DELETE CASCADE
) STRICT;

CREATE TABLE temp_evidence (
    id                          INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT,
    request_id                  INTEGER NOT NULL REFERENCES analysis_request (id) ON DELETE CASCADE,
    type                        TEXT    NOT NULL CHECK (type IN ('METADATA', 'INSTALLED_PROGRAM', 'RELATED_PATH', 'EXTERNAL_SEARCH', 'RELATIONSHIP')),
    source                      TEXT    NOT NULL,
    content                     TEXT    NOT NULL,
    source_program_id           INTEGER REFERENCES program (id) ON DELETE RESTRICT,
    content_hash                TEXT,
    collected_at                TEXT    NOT NULL,
    source_target_id            INTEGER,
    source_relationship_id      INTEGER REFERENCES relationship (id) ON DELETE RESTRICT,
    source_temp_relationship_id INTEGER,
    UNIQUE (request_id, id),
    FOREIGN KEY (request_id, source_target_id) REFERENCES request_target (request_id, target_id) ON DELETE CASCADE,
    FOREIGN KEY (request_id, source_temp_relationship_id) REFERENCES temp_relationship (request_id, id) ON DELETE RESTRICT,
    CONSTRAINT ck_temp_evidence_relationship_source CHECK (
        type <> 'RELATIONSHIP'
        OR (source_relationship_id IS NULL) <> (source_temp_relationship_id IS NULL)
    )
) STRICT;

CREATE TABLE temp_analysis_evidence (
    id                      INTEGER NOT NULL PRIMARY KEY,
    evidence_id             INTEGER REFERENCES evidence (id) ON DELETE RESTRICT,
    request_id              INTEGER NOT NULL,
    temp_analysis_result_id INTEGER NOT NULL,
    temp_evidence_id        INTEGER,
    FOREIGN KEY (request_id, temp_analysis_result_id) REFERENCES temp_analysis_result (request_id, id) ON DELETE CASCADE,
    FOREIGN KEY (request_id, temp_evidence_id) REFERENCES temp_evidence (request_id, id) ON DELETE CASCADE,
    CONSTRAINT ck_temp_analysis_evidence_one_source CHECK ((evidence_id IS NULL) <> (temp_evidence_id IS NULL))
) STRICT;

CREATE INDEX ix_temp_analysis_evidence_request ON temp_analysis_evidence (request_id);
CREATE UNIQUE INDEX ux_temp_analysis_evidence_confirmed
    ON temp_analysis_evidence (request_id, temp_analysis_result_id, evidence_id) WHERE evidence_id IS NOT NULL;
CREATE UNIQUE INDEX ux_temp_analysis_evidence_temp
    ON temp_analysis_evidence (request_id, temp_analysis_result_id, temp_evidence_id) WHERE temp_evidence_id IS NOT NULL;

CREATE TABLE temp_relationship_evidence (
    id               INTEGER NOT NULL PRIMARY KEY,
    evidence_id      INTEGER REFERENCES evidence (id) ON DELETE RESTRICT,
    request_id       INTEGER NOT NULL,
    relationship_id  INTEGER NOT NULL,
    temp_evidence_id INTEGER,
    FOREIGN KEY (request_id, relationship_id) REFERENCES temp_relationship (request_id, id) ON DELETE CASCADE,
    FOREIGN KEY (request_id, temp_evidence_id) REFERENCES temp_evidence (request_id, id) ON DELETE CASCADE,
    CONSTRAINT ck_temp_relationship_evidence_one_source CHECK ((evidence_id IS NULL) <> (temp_evidence_id IS NULL))
) STRICT;

CREATE INDEX ix_temp_relationship_evidence_request ON temp_relationship_evidence (request_id);
CREATE UNIQUE INDEX ux_temp_relationship_evidence_confirmed
    ON temp_relationship_evidence (request_id, relationship_id, evidence_id) WHERE evidence_id IS NOT NULL;
CREATE UNIQUE INDEX ux_temp_relationship_evidence_temp
    ON temp_relationship_evidence (request_id, relationship_id, temp_evidence_id) WHERE temp_evidence_id IS NOT NULL;

CREATE TABLE temp_group (
    id                INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT,
    request_id        INTEGER NOT NULL REFERENCES analysis_request (id) ON DELETE CASCADE,
    program_id        INTEGER NOT NULL REFERENCES program (id) ON DELETE RESTRICT,
    reasoning         TEXT    NOT NULL,
    grouping_revision INTEGER NOT NULL CHECK (grouping_revision >= 0),
    review_status     TEXT    NOT NULL CHECK (review_status IN ('VALID', 'NEEDS_REVIEW', 'SUPERSEDED')),
    submission_id     TEXT    NOT NULL,
    batch_id          INTEGER NOT NULL,
    UNIQUE (request_id, id),
    UNIQUE (request_id, program_id, grouping_revision),
    UNIQUE (request_id, submission_id),
    FOREIGN KEY (request_id, batch_id) REFERENCES analysis_batch (request_id, id) ON DELETE CASCADE
) STRICT;

CREATE TABLE temp_group_target (
    reanalysis_required INTEGER NOT NULL CHECK (reanalysis_required IN (0, 1)),
    request_id          INTEGER NOT NULL,
    temp_group_id       INTEGER NOT NULL,
    target_id           INTEGER NOT NULL,
    PRIMARY KEY (request_id, temp_group_id, target_id),
    FOREIGN KEY (request_id, temp_group_id) REFERENCES temp_group (request_id, id) ON DELETE CASCADE,
    FOREIGN KEY (request_id, target_id) REFERENCES request_target (request_id, target_id) ON DELETE CASCADE
) STRICT;

CREATE TABLE temp_group_target_role (
    request_id        INTEGER NOT NULL,
    temp_group_id     INTEGER NOT NULL,
    target_id         INTEGER NOT NULL,
    relationship_type TEXT    NOT NULL CHECK (relationship_type IN ('MAIN', 'CACHE', 'CONFIG', 'SHARED')),
    PRIMARY KEY (request_id, temp_group_id, target_id, relationship_type),
    FOREIGN KEY (request_id, temp_group_id, target_id)
        REFERENCES temp_group_target (request_id, temp_group_id, target_id) ON DELETE CASCADE
) STRICT;

CREATE TABLE temp_group_evidence (
    id               INTEGER NOT NULL PRIMARY KEY,
    evidence_id      INTEGER REFERENCES evidence (id) ON DELETE RESTRICT,
    request_id       INTEGER NOT NULL,
    temp_group_id    INTEGER NOT NULL,
    temp_evidence_id INTEGER,
    FOREIGN KEY (request_id, temp_group_id) REFERENCES temp_group (request_id, id) ON DELETE CASCADE,
    FOREIGN KEY (request_id, temp_evidence_id) REFERENCES temp_evidence (request_id, id) ON DELETE CASCADE,
    CONSTRAINT ck_temp_group_evidence_one_source CHECK ((evidence_id IS NULL) <> (temp_evidence_id IS NULL))
) STRICT;

CREATE INDEX ix_temp_group_evidence_request ON temp_group_evidence (request_id);
CREATE UNIQUE INDEX ux_temp_group_evidence_confirmed
    ON temp_group_evidence (request_id, temp_group_id, evidence_id) WHERE evidence_id IS NOT NULL;
CREATE UNIQUE INDEX ux_temp_group_evidence_temp
    ON temp_group_evidence (request_id, temp_group_id, temp_evidence_id) WHERE temp_evidence_id IS NOT NULL;

CREATE TABLE temp_grouping_report (
    id                INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT,
    request_id        INTEGER NOT NULL REFERENCES analysis_request (id) ON DELETE CASCADE,
    submitted_at      TEXT    NOT NULL,
    grouping_revision INTEGER NOT NULL CHECK (grouping_revision >= 0),
    validation_status TEXT    NOT NULL CHECK (validation_status IN ('PENDING', 'SUCCEEDED', 'FAILED', 'INVALIDATED')),
    submission_id     TEXT    NOT NULL,
    batch_id          INTEGER NOT NULL,
    UNIQUE (request_id, id),
    UNIQUE (request_id, grouping_revision),
    UNIQUE (request_id, submission_id),
    FOREIGN KEY (request_id, batch_id) REFERENCES analysis_batch (request_id, id) ON DELETE CASCADE
) STRICT;

CREATE TABLE temp_grouping_report_target (
    is_ungrouped INTEGER NOT NULL CHECK (is_ungrouped IN (0, 1)),
    request_id   INTEGER NOT NULL,
    report_id    INTEGER NOT NULL,
    target_id    INTEGER NOT NULL,
    PRIMARY KEY (request_id, report_id, target_id),
    FOREIGN KEY (request_id, report_id) REFERENCES temp_grouping_report (request_id, id) ON DELETE CASCADE,
    FOREIGN KEY (request_id, target_id) REFERENCES request_target (request_id, target_id) ON DELETE CASCADE
) STRICT;

CREATE TABLE temp_grouping_report_group (
    request_id INTEGER NOT NULL,
    report_id  INTEGER NOT NULL,
    group_id   INTEGER NOT NULL,
    PRIMARY KEY (request_id, report_id, group_id),
    FOREIGN KEY (request_id, report_id) REFERENCES temp_grouping_report (request_id, id) ON DELETE CASCADE,
    FOREIGN KEY (request_id, group_id) REFERENCES temp_group (request_id, id) ON DELETE RESTRICT
) STRICT;
