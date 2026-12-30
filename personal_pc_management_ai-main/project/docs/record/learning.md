# 경로 지정 시 상대경로가 아닌 절대경로가 권장되는 이유

- 상대 경로로 할 경우 잘못된 파일이나 없는 파일을 찾게 되는 문제를 막기 위해서

# SQLite

## Config

- SQLite 연결 전 설정

- enforceForeignKeys(true) : 외래 키 검사를 켬 (SQLite는 기본적으로 꺼져있고 연결마다 켜야함)
- setBusyTimeout(5000) : 잠금 대기 시간을 5초로 설정 / 다른 프로세스가 SQLite를 사용하는 경우 5초 대기 후 다시 접근하도록 함 -> 그래도 안 풀리면 SQLITE_BUSY 오류를 낸다

## jdbc

- Sqlite와 JDBC가 연결하기 위한 의존성을 통해 연결
- 구분자 `:`를 통해 db파일과 연결시킴
	- jdbc:sqlite:<path>

# Spring

## @SpringBootApplication

- 시작 전 필요한 파일들을 모음
	- @Component
	- @Service
	- @Configuration

	- Flyway
	- JdbcTemplate
- 이렇게 모아 관리하는 객체를 Bean이라고 한다
