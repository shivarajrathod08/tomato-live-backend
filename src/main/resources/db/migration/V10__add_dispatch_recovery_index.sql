CREATE INDEX idx_orders_ready_paid_updated_at
    ON orders (updated_at ASC, id ASC)
    WHERE status = 'READY' AND payment_status = 'SUCCEEDED';
