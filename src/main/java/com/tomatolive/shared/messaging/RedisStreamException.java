package com.tomatolive.shared.messaging;

public class RedisStreamException extends RuntimeException {

    public RedisStreamException(String message) {
        super(message);
    }

    public RedisStreamException(String message, Throwable cause) {
        super(message, cause);
    }
}
