CREATE TABLE payments (
    id UUID PRIMARY KEY,
    order_id UUID NOT NULL,
    provider VARCHAR(64) NOT NULL,
    provider_reference VARCHAR(255),
    amount NUMERIC(12, 2) NOT NULL,
    currency CHAR(3) NOT NULL,
    status VARCHAR(32) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT fk_payments_order FOREIGN KEY (order_id) REFERENCES orders (id) ON DELETE RESTRICT,
    CONSTRAINT chk_payments_provider_not_blank CHECK (btrim(provider) <> ''),
    CONSTRAINT chk_payments_provider_reference_not_blank CHECK (provider_reference IS NULL OR btrim(provider_reference) <> ''),
    CONSTRAINT chk_payments_amount_non_negative CHECK (amount >= 0),
    CONSTRAINT chk_payments_currency_iso CHECK (currency ~ '^[A-Z]{3}$'),
    CONSTRAINT chk_payments_status CHECK (status IN ('PENDING', 'SUCCEEDED', 'FAILED'))
);

CREATE UNIQUE INDEX uq_payments_order_succeeded ON payments (order_id) WHERE status = 'SUCCEEDED';
CREATE UNIQUE INDEX uq_payments_provider_reference ON payments (provider, provider_reference) WHERE provider_reference IS NOT NULL;
CREATE INDEX idx_payments_order_id ON payments (order_id);

CREATE TABLE payment_webhook_events (
    id UUID PRIMARY KEY,
    provider VARCHAR(64) NOT NULL,
    event_id VARCHAR(255) NOT NULL,
    event_type VARCHAR(128) NOT NULL,
    order_id UUID,
    amount NUMERIC(12, 2),
    payload_sha256 CHAR(64) NOT NULL,
    outcome VARCHAR(32) NOT NULL,
    received_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    processed_at TIMESTAMPTZ,
    CONSTRAINT uq_payment_webhook_events_provider_event UNIQUE (provider, event_id),
    CONSTRAINT fk_payment_webhook_events_order FOREIGN KEY (order_id) REFERENCES orders (id) ON DELETE RESTRICT,
    CONSTRAINT chk_payment_webhook_events_provider_not_blank CHECK (btrim(provider) <> ''),
    CONSTRAINT chk_payment_webhook_events_event_id_not_blank CHECK (btrim(event_id) <> ''),
    CONSTRAINT chk_payment_webhook_events_event_type_not_blank CHECK (btrim(event_type) <> ''),
    CONSTRAINT chk_payment_webhook_events_amount_non_negative CHECK (amount IS NULL OR amount >= 0),
    CONSTRAINT chk_payment_webhook_events_payload_sha256_hex CHECK (payload_sha256 ~ '^[0-9a-f]{64}$'),
    CONSTRAINT chk_payment_webhook_events_outcome CHECK (outcome IN ('RECEIVED', 'PROCESSED', 'DUPLICATE', 'REJECTED'))
);

CREATE INDEX idx_payment_webhook_events_order_id ON payment_webhook_events (order_id);
