-- 1. 요청을 종료한 처리. complete, cancel, fail이 경합해도 하나만 유효하도록 종료 상태와 함께 기록한다.
--    진행 중이면 NULL이다. 완료 분류(정상/일부 완료 등)는 저장하지 않는다.
ALTER TABLE analysis_request ADD COLUMN end_type TEXT CHECK (end_type IN ('COMPLETE', 'CANCEL', 'FAIL'));
UPDATE analysis_request SET end_type = 'CANCEL' WHERE status = 'ENDED' AND cancel_requested_at IS NOT NULL;

-- 2. 근거를 수집할 때 확인한 출처 대상의 메타데이터 지문. 근거 내용 자체의 지문인 content_hash와 구분한다.
--    기존 행은 수집 당시 지문을 알 수 없으므로 NULL(유효성 미확인)로 둔다.
ALTER TABLE temp_evidence ADD COLUMN source_metadata_hash TEXT;
ALTER TABLE temp_evidence ADD COLUMN source_direct_hash TEXT;
ALTER TABLE temp_evidence ADD COLUMN source_coverage_hash TEXT;

-- 3. 임시 근거의 유효성. 출처인 임시 관계의 내용이 바뀌면 CHANGED로 표시한다.
ALTER TABLE temp_evidence ADD COLUMN validity_status TEXT NOT NULL DEFAULT 'VALID'
    CHECK (validity_status IN ('VALID', 'CHANGED', 'UNVERIFIED'));
