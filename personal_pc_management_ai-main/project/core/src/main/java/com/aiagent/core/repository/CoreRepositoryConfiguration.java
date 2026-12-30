package com.aiagent.core.repository;

import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.Configuration;

/** 두 실행 모듈이 함께 사용하는 Repository를 등록한다. */
@Configuration(proxyBeanMethods = false)
@ComponentScan
public class CoreRepositoryConfiguration {
}
