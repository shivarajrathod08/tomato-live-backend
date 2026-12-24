package com.tomatolive.shared.messaging;

import java.util.List;

public record StreamBatch(List<StreamEventRecord> records, int malformedCount) {

    public StreamBatch {
        if (records == null) {
            throw new IllegalArgumentException("Stream batch records must not be null.");
        }
        if (malformedCount < 0) {
            throw new IllegalArgumentException("Malformed record count must not be negative.");
        }
        records = List.copyOf(records);
    }
}
