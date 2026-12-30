package com.aiagent.sqlite;

import java.sql.Connection;
import java.sql.DriverManager;
import java.time.LocalTime;

// 쓰기 잠금을 10초 동안 잡고, 그사이 LockB를 별도 프로세스로 실행한다
public class LockA {

	public static void main(String[] args) throws Exception {
		if (args.length != 1 || !args[0].matches("\\d{1,3}")) {
			System.err.println("사용법: LockA <B의 busy_timeout(초)>");
			System.exit(1);
		}

		try (Connection connection = DriverManager.getConnection("jdbc:sqlite:lock.db")) {
			FileRecordRepository repository = new FileRecordRepository(connection);
			repository.createTable();

			// 1. 등록만 하고 커밋하지 않는다 -> 쓰기 잠금을 잡은 상태
			connection.setAutoCommit(false);
			repository.insert("A", 100);
			print("등록(커밋 전) -> 쓰기 잠금 확보");

			// 2. 잠금을 잡은 직후 B를 실행한다
			Process b = startB(args[0]);

			// 3. 10초 뒤 커밋한다 -> 쓰기 잠금 해제
			Thread.sleep(10_000);
			connection.commit();
			print("커밋 완료 -> 쓰기 잠금 해제");

			// 4. B가 끝나면 결과를 확인한다
			b.waitFor();
			print("최종 데이터:");
			repository.findAll().forEach(System.out::println);
		}
	}

	private static Process startB(String timeoutSeconds) throws Exception {
		String classpath = System.getProperty("java.class.path");
		return new ProcessBuilder("java", "-cp", classpath, "com.aiagent.sqlite.LockB", timeoutSeconds)
			.inheritIO() // B의 출력을 같은 화면에 보여준다
			.start();
	}

	private static void print(String message) {
		System.out.println("[A PID=" + ProcessHandle.current().pid() + "] " + LocalTime.now() + " " + message);
	}

}
