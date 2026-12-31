-- 1. 초기 탐색의 진행 상태. COMPLETED가 아니면 대상을 선별하거나 결과를 확정할 수 없다.
--    일부 항목을 조회하지 못했어도 탐색을 끝까지 마쳤으면 COMPLETED이다. RUNNING인 채로 남은 요청은 비정상 종료된 것이다.
--    이 버전 이전에 만든 요청은 탐색을 마쳤는지 알 수 없으므로 NOT_STARTED로 둔다.
ALTER TABLE analysis_request ADD COLUMN collection_status TEXT NOT NULL DEFAULT 'NOT_STARTED'
    CHECK (collection_status IN ('NOT_STARTED', 'RUNNING', 'COMPLETED', 'FAILED'));

-- 2. size_bytes 중 시스템 보호 대상의 용량. 후보 선별에는 size_bytes에서 이 값을 뺀 용량을 사용한다.
ALTER TABLE temp_target_metadata ADD COLUMN protected_bytes INTEGER NOT NULL DEFAULT 0 CHECK (protected_bytes >= 0);

-- 3. 하위에 시스템 보호 대상이나 보호 여부를 모르는 항목이 있으면 1. 이런 폴더는 통째로 정리 후보가 될 수 없다.
ALTER TABLE temp_target_metadata ADD COLUMN contains_guarded INTEGER NOT NULL DEFAULT 0 CHECK (contains_guarded IN (0, 1));
