package com.aiagent.core.database;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;

import javax.sql.DataSource;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.sqlite.SQLiteConfig;
import org.sqlite.SQLiteDataSource;
import org.sqlite.SQLiteOpenMode;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(DatabaseProperties.class)
public class DatabaseConfiguration {

    /**
     * SQLite 연결을 만들어 주는 DataSource를 생성한다. 이 시점에는 연결하지 않는다.
     * 외래 키 검사와 busy_timeout은 DB 파일이 아닌 연결마다 적용되는 설정이므로 DataSource에서 모든 연결에 지정한다.
     * journal_mode는 SQLite 기본값(롤백 저널)을 유지하기 위해 지정하지 않는다.
     *
     * @param properties DB 경로, 잠금 대기 시간, 파일 생성 여부
     * @return 모든 연결에 같은 설정을 적용하는 DataSource
     */
    @Bean
    public DataSource dataSource(DatabaseProperties properties) {
        SQLiteConfig config = new SQLiteConfig();
        config.enforceForeignKeys(true);
        config.setBusyTimeout(properties.busyTimeoutMs());

        if (properties.createIfMissing()) {
            try {
                Files.createDirectories(properties.path().getParent());
            } catch (IOException e) {
                throw new UncheckedIOException("DB 폴더를 만들 수 없습니다: " + properties.path().getParent(), e);
            }
        } else {
            config.resetOpenMode(SQLiteOpenMode.CREATE);
        }

        SQLiteDataSource dataSource = new SQLiteDataSource(config);
        dataSource.setUrl("jdbc:sqlite:" + properties.path());
        return dataSource;
    }
}
