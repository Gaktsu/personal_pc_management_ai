package com.aiagent.sqlite;

import java.sql.Connection;
import java.sql.DriverManager;

// 카운터를 1 증가시키는 프로세스 (LostUpdateDemo가 두 개 실행한다)
public class CounterWorker {

	public static void main(String[] args) throws Exception {
		try (Connection connection = DriverManager.getConnection(CounterRepository.DB_URL)) {
			CounterRepository counter = new CounterRepository(connection);

			if (args[0].equals("1")) {
				int value = counter.read();
				print("조회: " + value);
				waitForStart();
				counter.save(value + 1);
				print("저장: " + (value + 1));
			}
			else {
				print("준비 완료");
				waitForStart();
				counter.increment();
				print("value = value + 1 실행");
			}
		}
	}

	// LostUpdateDemo가 입력을 닫을 때까지 여기서 멈춘다
	private static void waitForStart() throws Exception {
		System.in.read();
	}

	private static void print(String message) {
		System.out.println("[PID=" + ProcessHandle.current().pid() + "] " + message);
	}

}
