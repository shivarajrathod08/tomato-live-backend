package com.tomatolive.shared.messaging;

public record StreamConsumeResult(int acknowledgedCount, int failedCount, int malformedCount) {

    public StreamConsumeResult {
        if (acknowledgedCount < 0) {
            throw new IllegalArgumentException("acknowledgedCount must not be negative.");
        }
        if (failedCount < 0) {
            throw new IllegalArgumentException("failedCount must not be negative.");
        }
        if (malformedCount < 0) {
            throw new IllegalArgumentException("malformedCount must not be negative.");
        }
    }
}
