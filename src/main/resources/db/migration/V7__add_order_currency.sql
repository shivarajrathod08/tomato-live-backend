ALTER TABLE orders
    ADD COLUMN currency CHAR(3) NOT NULL DEFAULT 'INR',
    ADD CONSTRAINT chk_orders_currency_inr CHECK (currency = 'INR');
