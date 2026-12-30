package com.aiagent.core.database;

import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;

import org.springframework.core.convert.support.DefaultConversionService;
import org.springframework.jdbc.core.DataClassRowMapper;
import org.springframework.jdbc.core.RowMapper;

/** Java 값과 SQLite 컬럼 값 사이의 변환 규칙. */
public final class SqlValues {

    /** 문자열 정렬 순서가 시간 순서와 같도록 소수점 이하를 7자리(Windows 파일 시각 정밀도)로 고정한다. */
    private static final DateTimeFormatter TIMESTAMP = new DateTimeFormatterBuilder().appendInstant(7).toFormatter();

    private static final DefaultConversionService CONVERSION = new DefaultConversionService();

    static {
        CONVERSION.addConverter(String.class, Instant.class, Instant::parse);
    }

    private SqlValues() {
    }

    /**
     * Java 값을 SQL의 ?에 바인딩할 값으로 변환한다. enum은 이름, 시각은 UTC 문자열, boolean은 0/1로 바꾼다.
     *
     * @param values SQL의 ? 순서와 같은 값 목록. null은 SQL NULL로 전달된다
     * @return 변환된 값 배열
     */
    public static Object[] params(Object... values) {
        Object[] converted = new Object[values.length];
        for (int i = 0; i < values.length; i++) {
            converted[i] = switch (values[i]) {
                case Enum<?> value -> value.name();
                case Instant value -> TIMESTAMP.format(value);
                case Boolean value -> value ? 1 : 0;
                case null, default -> values[i];
            };
        }
        return converted;
    }

    /**
     * 조회 결과 한 행을 record로 바꾸는 매퍼를 만든다. snake_case 컬럼을 같은 이름의 구성 요소에 넣는다.
     * NULL은 0이 아닌 null로 읽는다.
     *
     * @param recordType 결과를 담을 record 클래스
     * @return 해당 record용 RowMapper
     */
    public static <T> RowMapper<T> rowMapper(Class<T> recordType) {
        return DataClassRowMapper.newInstance(recordType, CONVERSION);
    }
}
