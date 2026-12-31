-- 외부 검색 서비스의 사용량. 무료 사용량은 요청이 아니라 서비스 계정에 적용되므로 요청이 끝나도 삭제하지 않는다.
-- DAY는 검색 횟수, MONTH는 크레딧을 센다. 기간은 UTC 기준이다. 한도는 설정값이므로 저장하지 않는다.
CREATE TABLE external_search_usage (
    provider    TEXT    NOT NULL,
    period_type TEXT    NOT NULL CHECK (period_type IN ('DAY', 'MONTH')),
    period      TEXT    NOT NULL,
    used_value  INTEGER NOT NULL CHECK (used_value >= 0),
    PRIMARY KEY (provider, period_type, period)
) STRICT;
