package com.aiagent.mcpserver.search;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * 외부 검색 사용량의 한도. 0이면 검색하지 않는다.
 *
 * @param dailyLimit 하루에 보낼 수 있는 검색 횟수
 * @param monthlyCreditLimit 한 달에 사용할 수 있는 크레딧. 서비스의 무료 크레딧보다 크게 지정해도 무료 크레딧까지만 사용한다
 */
@ConfigurationProperties("pc-agent.search")
public record SearchProperties(@DefaultValue("30") int dailyLimit, @DefaultValue("1000") int monthlyCreditLimit) {
}
