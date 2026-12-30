package com.aiagent.sqlite;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

// 카운터 관련 SQL 모음. 자동 커밋 상태로 쓰므로 메서드 하나가 트랜잭션 하나다
public class CounterRepository {

	static final String DB_URL = "jdbc:sqlite:counter.db";

	private final Connection connection;

	public CounterRepository(Connection connection) {
		this.connection = connection;
	}

	public void reset() throws SQLException {
		execute("CREATE TABLE IF NOT EXISTS counter (id INTEGER PRIMARY KEY, value INTEGER NOT NULL)");
		execute("INSERT OR REPLACE INTO counter (id, value) VALUES (1, 10)");
	}

	public int read() throws SQLException {
		try (Statement statement = connection.createStatement();
				ResultSet row = statement.executeQuery("SELECT value FROM counter")) {
			row.next();
			return row.getInt("value");
		}
	}

	// 테스트 1: Java가 계산한 값을 저장한다
	public void save(int value) throws SQLException {
		execute("UPDATE counter SET value = " + value);
	}

	// 테스트 2: DB가 직접 1을 더한다
	public void increment() throws SQLException {
		execute("UPDATE counter SET value = value + 1");
	}

	private void execute(String sql) throws SQLException {
		try (Statement statement = connection.createStatement()) {
			statement.executeUpdate(sql);
		}
	}

}
