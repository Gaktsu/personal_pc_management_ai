package com.aiagent.core.repository;

/** 요청에 허용되지 않았거나 존재하지 않는 데이터를 사용하려 할 때 발생한다. */
public class RequestAccessException extends RuntimeException {

    public RequestAccessException(String message) {
        super(message);
    }
}
