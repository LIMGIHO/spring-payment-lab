CREATE TABLE settlement_batches (
    settlement_date DATE PRIMARY KEY,
    payment_count BIGINT NOT NULL DEFAULT 0,
    gross_amount BIGINT NOT NULL DEFAULT 0,
    fee_amount BIGINT NOT NULL DEFAULT 0,
    net_amount BIGINT NOT NULL DEFAULT 0,
    status VARCHAR(16) NOT NULL DEFAULT 'MATCHED' CHECK (status IN ('MATCHED', 'MISMATCHED'))
);

CREATE TABLE settlement_items (
    payment_id BIGINT PRIMARY KEY REFERENCES payments(id),
    settlement_date DATE NOT NULL REFERENCES settlement_batches(settlement_date),
    order_id VARCHAR(100) NOT NULL,
    gross_amount BIGINT NOT NULL,
    fee_amount BIGINT NOT NULL,
    net_amount BIGINT NOT NULL
);
CREATE INDEX idx_settlement_items_date ON settlement_items (settlement_date);
CREATE INDEX idx_payments_approved_updated_at ON payments (updated_at) WHERE status = 'APPROVED';

CREATE TABLE reconciliation_discrepancies (
    settlement_date DATE NOT NULL REFERENCES settlement_batches(settlement_date),
    order_id VARCHAR(100) NOT NULL,
    type VARCHAR(24) NOT NULL CHECK (type IN ('MISSING_IN_PG', 'MISSING_IN_INTERNAL', 'AMOUNT_MISMATCH')),
    internal_amount BIGINT,
    pg_amount BIGINT,
    PRIMARY KEY (settlement_date, order_id)
);
