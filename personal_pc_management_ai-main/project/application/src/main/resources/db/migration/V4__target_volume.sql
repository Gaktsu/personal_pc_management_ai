-- 대상을 확인한 저장 장치의 식별값. 같은 드라이브 문자에 다른 장치가 연결된 상황을 삭제와 구분하는 데 사용한다.
-- NULL은 장치를 확인하지 못했다는 뜻이며, 이 경우 대상이 보이지 않아도 삭제로 확정하지 않는다.
ALTER TABLE target ADD COLUMN volume_id TEXT;
ALTER TABLE temp_target_metadata ADD COLUMN volume_id TEXT;
