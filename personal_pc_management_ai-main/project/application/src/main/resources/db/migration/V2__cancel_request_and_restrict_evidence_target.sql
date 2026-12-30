-- 1. 분석 취소 요청 시각. NULL이면 취소 요청이 없는 상태이다.
ALTER TABLE analysis_request ADD COLUMN cancel_requested_at TEXT;

-- 2. temp_evidence -> request_target 삭제 정책을 CASCADE에서 RESTRICT로 변경한다.
--    SQLite는 FK를 직접 변경할 수 없어 테이블을 다시 만든다. 외래 키 검사가 켜진 상태에서 테이블을 DROP하면
--    자식 행이 CASCADE로 삭제되므로, 근거 연결 행을 먼저 옮겨 두었다가 복원한다.
CREATE TEMP TABLE backup_analysis_evidence AS SELECT * FROM temp_analysis_evidence;
CREATE TEMP TABLE backup_relationship_evidence AS SELECT * FROM temp_relationship_evidence;
CREATE TEMP TABLE backup_group_evidence AS SELECT * FROM temp_group_evidence;
DELETE FROM temp_analysis_evidence;
DELETE FROM temp_relationship_evidence;
DELETE FROM temp_group_evidence;

CREATE TABLE temp_evidence_new (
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
    FOREIGN KEY (request_id, source_target_id) REFERENCES request_target (request_id, target_id) ON DELETE RESTRICT,
    FOREIGN KEY (request_id, source_temp_relationship_id) REFERENCES temp_relationship (request_id, id) ON DELETE RESTRICT,
    CONSTRAINT ck_temp_evidence_relationship_source CHECK (
        type <> 'RELATIONSHIP'
        OR (source_relationship_id IS NULL) <> (source_temp_relationship_id IS NULL)
    )
) STRICT;

-- 이미 삭제된 ID도 재사용하지 않도록 AUTOINCREMENT 발급 위치를 이어받는다.
INSERT INTO sqlite_sequence (name, seq)
    SELECT 'temp_evidence_new', seq FROM sqlite_sequence WHERE name = 'temp_evidence';
INSERT INTO temp_evidence_new SELECT * FROM temp_evidence;
DROP TABLE temp_evidence;
ALTER TABLE temp_evidence_new RENAME TO temp_evidence;

INSERT INTO temp_analysis_evidence SELECT * FROM backup_analysis_evidence;
INSERT INTO temp_relationship_evidence SELECT * FROM backup_relationship_evidence;
INSERT INTO temp_group_evidence SELECT * FROM backup_group_evidence;
DROP TABLE backup_analysis_evidence;
DROP TABLE backup_relationship_evidence;
DROP TABLE backup_group_evidence;
