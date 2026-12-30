package com.aiagent.sqlite;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.LocalTime;

// A가 쓰기 잠금을 잡고 있는 동안 등록을 시도한다 (LockA가 실행한다)
public class LockB {

	public static void main(String[] args) throws Exception {
		int timeoutSeconds = Integer.parseInt(args[0]);

		try (Connection connection = DriverManager.getConnection("jdbc:sqlite:lock.db")) {
			FileRecordRepository repository = new FileRecordRepository(connection);
			repository.setBusyTimeout(timeoutSeconds);
			print("등록 시도: busy_timeout=" + timeoutSeconds + "초");

			long start = System.currentTimeMillis();
			try {
				repository.insert("B-" + timeoutSeconds + "s", 200);
				print("성공");
			}
			catch (SQLException e) {
				print("실패: " + e);
			}
			print("대기 시간: " + (System.currentTimeMillis() - start) + "ms");
		}
	}

	private static void print(String message) {
		System.out.println("[B PID=" + ProcessHandle.current().pid() + "] " + LocalTime.now() + " " + message);
	}

}
