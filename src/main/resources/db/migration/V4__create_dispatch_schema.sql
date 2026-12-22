CREATE TABLE dispatch_offers (
    id UUID PRIMARY KEY,
    order_id UUID NOT NULL,
    rider_id UUID NOT NULL,
    status VARCHAR(32) NOT NULL,
    distance_meters NUMERIC(10, 2) NOT NULL,
    expires_at TIMESTAMPTZ NOT NULL,
    responded_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT uq_dispatch_offers_id_order_rider UNIQUE (id, order_id, rider_id),
    CONSTRAINT fk_dispatch_offers_order FOREIGN KEY (order_id) REFERENCES orders (id) ON DELETE RESTRICT,
    CONSTRAINT fk_dispatch_offers_rider FOREIGN KEY (rider_id) REFERENCES riders (id) ON DELETE RESTRICT,
    CONSTRAINT chk_dispatch_offers_status CHECK (status IN ('PENDING', 'ACCEPTED', 'REJECTED', 'EXPIRED', 'CANCELLED')),
    CONSTRAINT chk_dispatch_offers_distance_meters CHECK (distance_meters BETWEEN 0 AND 99999999.99),
    CONSTRAINT chk_dispatch_offers_expiry_after_creation CHECK (expires_at > created_at)
);

CREATE UNIQUE INDEX uq_dispatch_offers_order_pending ON dispatch_offers (order_id) WHERE status = 'PENDING';
CREATE INDEX idx_dispatch_offers_rider_status ON dispatch_offers (rider_id, status);
CREATE INDEX idx_dispatch_offers_status_expires_at ON dispatch_offers (status, expires_at);
CREATE INDEX idx_dispatch_offers_order_rider ON dispatch_offers (order_id, rider_id);

CREATE TABLE rider_assignments (
    id UUID PRIMARY KEY,
    order_id UUID NOT NULL,
    rider_id UUID NOT NULL,
    offer_id UUID NOT NULL,
    status VARCHAR(32) NOT NULL,
    assigned_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    released_at TIMESTAMPTZ,
    CONSTRAINT uq_rider_assignments_offer_id UNIQUE (offer_id),
    CONSTRAINT fk_rider_assignments_order FOREIGN KEY (order_id) REFERENCES orders (id) ON DELETE RESTRICT,
    CONSTRAINT fk_rider_assignments_rider FOREIGN KEY (rider_id) REFERENCES riders (id) ON DELETE RESTRICT,
    CONSTRAINT fk_rider_assignments_offer FOREIGN KEY (offer_id, order_id, rider_id) REFERENCES dispatch_offers (id, order_id, rider_id) ON DELETE RESTRICT,
    CONSTRAINT chk_rider_assignments_status CHECK (status IN ('ACTIVE', 'COMPLETED', 'CANCELLED')),
    CONSTRAINT chk_rider_assignments_released_after_assigned CHECK (released_at IS NULL OR released_at >= assigned_at)
);

CREATE UNIQUE INDEX uq_rider_assignments_order_active ON rider_assignments (order_id) WHERE status = 'ACTIVE';
CREATE INDEX idx_rider_assignments_rider_status ON rider_assignments (rider_id, status);

CREATE TABLE outbox_events (
    id UUID PRIMARY KEY,
    aggregate_type VARCHAR(64) NOT NULL,
    aggregate_id UUID NOT NULL,
    event_type VARCHAR(128) NOT NULL,
    payload JSONB NOT NULL,
    status VARCHAR(32) NOT NULL DEFAULT 'PENDING',
    attempts INTEGER NOT NULL DEFAULT 0,
    next_attempt_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    locked_at TIMESTAMPTZ,
    locked_by VARCHAR(128),
    last_error VARCHAR(1000),
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    published_at TIMESTAMPTZ,
    CONSTRAINT uq_outbox_events_aggregate_event UNIQUE (aggregate_type, aggregate_id, event_type),
    CONSTRAINT chk_outbox_events_aggregate_type_not_blank CHECK (btrim(aggregate_type) <> ''),
    CONSTRAINT chk_outbox_events_event_type_not_blank CHECK (btrim(event_type) <> ''),
    CONSTRAINT chk_outbox_events_status CHECK (status IN ('PENDING', 'PROCESSING', 'PUBLISHED', 'FAILED')),
    CONSTRAINT chk_outbox_events_attempts_non_negative CHECK (attempts >= 0),
    CONSTRAINT chk_outbox_events_locked_by_not_blank CHECK (locked_by IS NULL OR btrim(locked_by) <> '')
);

CREATE INDEX idx_outbox_events_status_next_attempt ON outbox_events (status, next_attempt_at);
CREATE INDEX idx_outbox_events_aggregate ON outbox_events (aggregate_type, aggregate_id);
