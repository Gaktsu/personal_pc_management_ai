package com.aiagent.sqlite;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.LocalTime;

// 2초마다 데이터를 한 건씩 저장한다 (Ctrl+C로 종료)
public class ProgramA {

	public static void main(String[] args) throws Exception {
		try (Connection connection = DriverManager.getConnection("jdbc:sqlite:shared.db")) {
			FileRecordRepository repository = new FileRecordRepository(connection);
			repository.createTable();
			print("시작, journal_mode=" + repository.journalMode());

			while (true) {
				try {
					long id = repository.insert("A-" + LocalTime.now().withNano(0), 100);
					print("저장 성공: id=" + id);
				}
				catch (SQLException e) {
					print("저장 실패: " + e.getMessage()); // 멈추지 않고 다음 주기에 다시 저장한다
				}
				Thread.sleep(2000);
			}
		}
	}

	private static void print(String message) {
		System.out.println("[A PID=" + ProcessHandle.current().pid() + "] " + LocalTime.now() + " " + message);
	}

}
