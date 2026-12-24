package com.tomatolive.shared.messaging;

public record StreamEventRecord(String recordId, String streamKey, StreamEventMessage message) {

    public StreamEventRecord {
        if (recordId == null || recordId.isBlank()) {
            throw new IllegalArgumentException("Stream record ID must not be blank.");
        }
        if (streamKey == null || streamKey.isBlank()) {
            throw new IllegalArgumentException("Stream key must not be blank.");
        }
        if (message == null) {
            throw new IllegalArgumentException("Stream event message must not be null.");
        }
    }
}
