package com.aiagent.sqlite;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.LocalTime;
import java.util.List;

// 1초마다 전체 데이터를 조회한다 (Ctrl+C로 종료)
public class ProgramB {

	public static void main(String[] args) throws Exception {
		// ProgramA와 같은 DB 파일
		try (Connection connection = DriverManager.getConnection("jdbc:sqlite:shared.db")) {
			FileRecordRepository repository = new FileRecordRepository(connection);
			repository.createTable(); // B를 먼저 실행해도 되도록 테이블을 준비한다
			print("시작, journal_mode=" + repository.journalMode());

			while (true) {
				try {
					List<FileRecord> records = repository.findAll();
					print("조회 성공: " + records.size() + "건");
					records.forEach(System.out::println);
				}
				catch (SQLException e) {
					print("조회 실패: " + e.getMessage()); // 멈추지 않고 다음 주기에 다시 조회한다
				}
				Thread.sleep(1000);
			}
		}
	}

	private static void print(String message) {
		System.out.println("[B PID=" + ProcessHandle.current().pid() + "] " + LocalTime.now() + " " + message);
	}

}
