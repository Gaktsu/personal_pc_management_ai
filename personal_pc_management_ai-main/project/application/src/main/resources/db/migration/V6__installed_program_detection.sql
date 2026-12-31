-- 1. 프로그램을 다시 찾는 식별 정보. "출처\키이름"을 \로 이어 붙인다. 레지스트리 키 이름에는 \를 쓸 수 없으므로 구분할 수 있다.
--    이름만으로는 같은 프로그램이라고 볼 수 없다. NULL이면 등록 위치를 모르므로 목록에 없어도 제거 여부를 판단하지 않는다.
ALTER TABLE program_metadata ADD COLUMN registrations TEXT;
ALTER TABLE temp_program_observation ADD COLUMN registrations TEXT;

-- 2. 이전 확정 설치 정보와 비교한 결과. REMOVAL_SUSPECTED는 조회에 성공한 목록에 없다는 뜻이며 제거 확정이 아니다.
ALTER TABLE temp_program_observation ADD COLUMN change_status TEXT NOT NULL DEFAULT 'UNKNOWN'
    CHECK (change_status IN ('NEW_OBSERVATION', 'CHANGED', 'UNCHANGED', 'REMOVAL_SUSPECTED', 'UNKNOWN'))
    CONSTRAINT ck_temp_program_removal_unconfirmed
        CHECK (change_status <> 'REMOVAL_SUSPECTED' OR installation_status = 'UNKNOWN');

-- 3. 설치 목록의 출처별 조회 결과. 조회 실패와 목록에 없는 것을 구분하는 데 사용한다.
CREATE TABLE temp_program_source (
    request_id    INTEGER NOT NULL REFERENCES analysis_request (id) ON DELETE CASCADE,
    source        TEXT    NOT NULL CHECK (source IN ('HKLM_64', 'HKLM_32', 'HKCU', 'HKCU_WOW64')),
    scan_status   TEXT    NOT NULL CHECK (scan_status IN ('SUCCESS', 'PARTIAL_SUCCESS', 'FAILED')),
    failure_code  TEXT,
    program_count INTEGER NOT NULL CHECK (program_count >= 0),
    collected_at  TEXT    NOT NULL,
    PRIMARY KEY (request_id, source)
) STRICT;
