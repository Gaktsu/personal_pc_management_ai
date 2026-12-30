package com.aiagent.demo;

import java.io.FileOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.util.ArrayList;
import java.util.List;

import org.springframework.ai.tool.ToolCallbackProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.ai.tool.method.MethodToolCallbackProvider;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;

@SpringBootApplication
public class DemoApplication {

	public static void main(String[] args) throws IOException {
		// stderr를 실행 경로의 stderr.log로 보낸다 (없으면 생성, 있으면 이어쓰기)
		System.setErr(new PrintStream(new FileOutputStream("stderr.log", true), true));
		SpringApplication.run(DemoApplication.class, args);
	}

	// app.tools=calculator|fs 로 노출할 도구 묶음을 고른다 (기본: 전부)
	@Bean
	ToolCallbackProvider tools(@Value("${app.tools:all}") String tools) {
		List<Object> objects = new ArrayList<>();
		objects.add(new FileSystemTools());
		return MethodToolCallbackProvider.builder().toolObjects(objects.toArray()).build();
	}

}
