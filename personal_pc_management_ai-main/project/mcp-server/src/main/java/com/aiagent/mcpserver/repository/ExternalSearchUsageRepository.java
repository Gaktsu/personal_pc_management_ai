package com.aiagent.mcpserver.repository;

import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.Optional;

import com.aiagent.core.model.SearchUsagePeriod;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** 외부 검색 서비스의 일일·월간 사용량. 모든 요청과 프로세스가 같은 행을 사용하며 요청이 끝나도 남는다. */
@Repository
public class ExternalSearchUsageRepository {

    private final JdbcTemplate jdbc;

    public ExternalSearchUsageRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * 외부 API를 호출하기 전에 검색 한 번의 사용량을 예약한다. 호출한 쪽의 쓰기 트랜잭션 안에서만 사용한다.
     *
     * @param provider 검색 서비스 이름
     * @param now 현재 시각. UTC 날짜와 월을 기준으로 센다
     * @param credits 검색 한 번에 사용하는 크레딧
     * @return 한도를 넘은 기간. 예약했으면 빈 값. 값이 있으면 호출한 쪽이 트랜잭션을 취소해야 한다
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public Optional<SearchUsagePeriod> reserve(String provider, Instant now, int credits, long dailyLimit, long monthlyLimit) {
        LocalDate day = LocalDate.ofInstant(now, ZoneOffset.UTC);
        if (!add(provider, SearchUsagePeriod.MONTH, YearMonth.from(day).toString(), credits, monthlyLimit)) {
            return Optional.of(SearchUsagePeriod.MONTH);
        }
        return add(provider, SearchUsagePeriod.DAY, day.toString(), 1, dailyLimit) ? Optional.empty() : Optional.of(SearchUsagePeriod.DAY);
    }

    private boolean add(String provider, SearchUsagePeriod type, String period, int amount, long limit) {
        jdbc.update("INSERT INTO external_search_usage VALUES (?, ?, ?, 0) ON CONFLICT DO NOTHING",
                provider, type.name(), period);
        // 더한 결과가 한도 이하일 때만 바뀐다. 한도 검사와 증가를 한 문장으로 처리하므로 동시에 호출해도 한도를 넘지 않는다.
        return jdbc.update("""
                UPDATE external_search_usage SET used_value = used_value + ?1
                WHERE provider = ?2 AND period_type = ?3 AND period = ?4 AND used_value + ?1 <= ?5""",
                amount, provider, type.name(), period, limit) > 0;
    }
}
