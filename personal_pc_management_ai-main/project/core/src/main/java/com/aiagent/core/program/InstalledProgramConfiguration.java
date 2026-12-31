package com.aiagent.core.program;

import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.Configuration;

/** 두 실행 모듈이 함께 사용하는 설치 프로그램 조회 기능을 등록한다. */
@Configuration(proxyBeanMethods = false)
@ComponentScan
public class InstalledProgramConfiguration {
}
