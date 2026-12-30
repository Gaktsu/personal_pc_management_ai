package com.aiagent.sqlite;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;

// 등록, 조회, 트랜잭션(커밋/롤백) 실습
public class SqliteDemo {

	public static void main(String[] args) throws Exception {
		if (!isValid(args)) {
			System.err.println("사용법: add <name> <size_bytes> | list | tx-commit | tx-rollback");
			System.exit(1);
		}

		// test.db가 없으면 새로 만들고, 있으면 기존 파일을 연다
		try (Connection connection = DriverManager.getConnection("jdbc:sqlite:test.db")) {
			FileRecordRepository repository = new FileRecordRepository(connection);
			repository.createTable();

			switch (args[0]) {
				case "add" -> System.out.println("등록 완료: id=" + repository.insert(args[1], Long.parseLong(args[2])));
				case "list" -> repository.findAll().forEach(System.out::println);
				case "tx-commit" -> testCommit(connection, repository);
				case "tx-rollback" -> testRollback(connection, repository);
			}
		}
	}

	// 테스트 1: 3개 등록 -> 커밋 -> 3개 모두 저장된다
	private static void testCommit(Connection connection, FileRecordRepository repository) throws SQLException {
		printCount("시작 전", repository);
		connection.setAutoCommit(false);

		repository.insert("commit-1", 100);
		repository.insert("commit-2", 100);
		repository.insert("commit-3", 100);
		connection.commit();

		printCount("커밋 후", repository);
	}

	// 테스트 2: 2개 등록 -> 세 번째에서 오류 -> 롤백 -> 하나도 저장되지 않는다
	private static void testRollback(Connection connection, FileRecordRepository repository) throws SQLException {
		printCount("시작 전", repository);
		connection.setAutoCommit(false);

		try {
			repository.insert("rollback-1", 100);
			repository.insert("rollback-2", 100);
			repository.insert(null, 100); // name은 NOT NULL이라 여기서 오류가 난다
			connection.commit();
		}
		catch (SQLException e) {
			System.out.println("오류 발생: " + e.getMessage());
			printCount("롤백 전", repository);
			connection.rollback();
		}

		printCount("롤백 후", repository);
	}

	private static void printCount(String when, FileRecordRepository repository) throws SQLException {
		System.out.println(when + ": " + repository.findAll().size() + "개");
	}

	private static boolean isValid(String[] args) {
		String command = String.join(" ", args);
		return command.matches("list|tx-commit|tx-rollback")
				|| args.length == 3 && args[0].equals("add") && args[2].matches("\\d{1,18}");
	}

}
