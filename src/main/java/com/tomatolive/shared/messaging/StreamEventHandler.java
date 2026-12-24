package com.tomatolive.shared.messaging;

@FunctionalInterface
public interface StreamEventHandler {

    void handle(StreamEventRecord record);
}
