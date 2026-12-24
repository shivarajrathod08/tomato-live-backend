package com.tomatolive.shared.messaging;

public final class RedisStreamConstants {

    public static final String DISPATCH_STREAM_KEY = "tomato:dispatch:events";
    public static final String FIELD_EVENT_ID = "event_id";
    public static final String FIELD_AGGREGATE_TYPE = "aggregate_type";
    public static final String FIELD_AGGREGATE_ID = "aggregate_id";
    public static final String FIELD_EVENT_TYPE = "event_type";
    public static final String FIELD_PAYLOAD = "payload";
    public static final String FIELD_CREATED_AT = "created_at";

    private RedisStreamConstants() {
    }
}
