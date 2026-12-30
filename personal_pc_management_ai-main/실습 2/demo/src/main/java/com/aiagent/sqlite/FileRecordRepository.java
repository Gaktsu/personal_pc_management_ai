package com.aiagent.sqlite;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

public class FileRecordRepository {

	private final Connection connection;

	public FileRecordRepository(Connection connection) {
		this.connection = connection;
	}

	// IF NOT EXISTS: 재실행해도 기존 테이블과 데이터를 그대로 둔다
	public void createTable() throws SQLException {
		try (Statement statement = connection.createStatement()) {
			statement.execute("""
					CREATE TABLE IF NOT EXISTS test_file (
						id INTEGER PRIMARY KEY AUTOINCREMENT,
						name TEXT NOT NULL,
						size_bytes INTEGER NOT NULL
					)
					""");
		}
	}

	// 등록 후 DB가 생성한 id를 반환한다
	public long insert(String name, long sizeBytes) throws SQLException {
		String sql = "INSERT INTO test_file (name, size_bytes) VALUES (?, ?)";
		try (PreparedStatement statement = connection.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
			statement.setString(1, name);
			statement.setLong(2, sizeBytes);
			statement.executeUpdate();
			try (ResultSet keys = statement.getGeneratedKeys()) {
				keys.next();
				return keys.getLong(1);
			}
		}
	}

	public List<FileRecord> findAll() throws SQLException {
		String sql = "SELECT id, name, size_bytes FROM test_file ORDER BY id";
		try (PreparedStatement statement = connection.prepareStatement(sql);
				ResultSet rows = statement.executeQuery()) {
			List<FileRecord> records = new ArrayList<>();
			while (rows.next()) {
				records.add(new FileRecord(rows.getLong("id"), rows.getString("name"), rows.getLong("size_bytes")));
			}
			return records;
		}
	}

	// 현재 저널 모드를 조회만 한다 (SQLite 기본값: delete = 롤백 저널)
	public String journalMode() throws SQLException {
		try (Statement statement = connection.createStatement();
				ResultSet row = statement.executeQuery("PRAGMA journal_mode")) {
			row.next();
			return row.getString(1);
		}
	}

	// DB가 잠겨 있으면 바로 실패하지 않고 최대 이 시간까지 기다린다
	public void setBusyTimeout(int seconds) throws SQLException {
		try (Statement statement = connection.createStatement()) {
			statement.execute("PRAGMA busy_timeout = " + seconds * 1000);
		}
	}

}
