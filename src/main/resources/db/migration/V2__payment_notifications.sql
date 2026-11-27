CREATE INDEX outbox_payment_event_idx ON outbox_event (payment_id, id DESC);

CREATE TABLE payment_notification_read (
    owner_id uuid NOT NULL REFERENCES customer_account,
    event_id bigint NOT NULL REFERENCES outbox_event ON DELETE CASCADE,
    read_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (owner_id, event_id)
);

CREATE TABLE notification_device (
    session_id uuid PRIMARY KEY REFERENCES auth_session ON DELETE CASCADE,
    token_hash char(64) NOT NULL UNIQUE,
    encrypted_token bytea NOT NULL,
    registered_at timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE notification_push (
    session_id uuid NOT NULL REFERENCES notification_device ON DELETE CASCADE,
    event_id bigint NOT NULL REFERENCES outbox_event ON DELETE CASCADE,
    run_at timestamptz NOT NULL DEFAULT now(),
    attempt int NOT NULL DEFAULT 0 CHECK (attempt >= 0),
    lease uuid,
    PRIMARY KEY (session_id, event_id)
);
CREATE INDEX notification_push_due_idx ON notification_push (run_at, event_id);
