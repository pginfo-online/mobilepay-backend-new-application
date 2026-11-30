CREATE TABLE cashfree_dispute (
    id varchar(32) PRIMARY KEY,
    order_id varchar(80) NOT NULL,
    capture_id varchar(80) NOT NULL,
    amount_minor bigint NOT NULL CHECK (amount_minor >= 0),
    status varchar(80) NOT NULL,
    phase varchar(80) NOT NULL,
    reason varchar(80) NOT NULL,
    created_at timestamptz NOT NULL,
    updated_at timestamptz NOT NULL,
    respond_by timestamptz
);
CREATE INDEX cashfree_dispute_created_idx ON cashfree_dispute (created_at DESC, id DESC);
