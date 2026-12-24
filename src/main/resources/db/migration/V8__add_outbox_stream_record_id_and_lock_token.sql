ALTER TABLE outbox_events
    ADD COLUMN stream_record_id VARCHAR(64),
    ADD COLUMN lock_token UUID;

UPDATE outbox_events
SET status = 'PENDING',
    locked_at = NULL,
    locked_by = NULL
WHERE status = 'PROCESSING'
  AND lock_token IS NULL;

ALTER TABLE outbox_events
    ADD CONSTRAINT chk_outbox_events_stream_record_id_not_blank
        CHECK (stream_record_id IS NULL OR btrim(stream_record_id) <> ''),
    ADD CONSTRAINT chk_outbox_events_processing_lock_token
        CHECK (status <> 'PROCESSING' OR lock_token IS NOT NULL);

CREATE INDEX idx_outbox_events_processing_locked_at
    ON outbox_events (locked_at)
    WHERE status = 'PROCESSING';
