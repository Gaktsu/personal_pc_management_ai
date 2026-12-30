package com.aiagent.core.testing;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Arrays;
import java.util.Comparator;

import javax.sql.DataSource;

import com.aiagent.core.database.DatabaseConfiguration;
import com.aiagent.core.database.DatabaseProperties;

import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;

/** 실제 마이그레이션 SQL을 버전 순서로 적용한 임시 DB를 만든다. */
public final class TestDatabase {

    private TestDatabase() {
    }

    public static DataSource create(Path path) {
        DataSource dataSource = new DatabaseConfiguration().dataSource(new DatabaseProperties(path, 5000, true));
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            Resource[] scripts = new PathMatchingResourcePatternResolver().getResources("classpath:test-schema/V*.sql");
            Arrays.sort(scripts, Comparator.comparingInt(
                    script -> Integer.parseInt(script.getFilename().replaceAll("V(\\d+)__.*", "$1"))));
            for (Resource script : scripts) {
                statement.executeUpdate(script.getContentAsString(StandardCharsets.UTF_8));
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
        return dataSource;
    }
}
