-- V8: Upgrade FCM multi-device support, generalized user notifications, and Gift Me module

-- 1. Allow GIFT as a payment kind
ALTER TABLE payment DROP CONSTRAINT IF EXISTS payment_kind_check;
ALTER TABLE payment ADD CONSTRAINT payment_kind_check CHECK (kind IN ('PREPAID','DTH','BBPS','GIFT'));

-- 2. Enrich notification_device with device metadata for multi-device lifecycle
ALTER TABLE notification_device
    ADD COLUMN IF NOT EXISTS platform varchar(16) NOT NULL DEFAULT 'ANDROID',
    ADD COLUMN IF NOT EXISTS device_id varchar(128),
    ADD COLUMN IF NOT EXISTS app_version varchar(32),
    ADD COLUMN IF NOT EXISTS updated_at timestamptz NOT NULL DEFAULT now();

-- 3. Unified user notifications (Gift Me & future non-payment or multi-actor events)
CREATE TABLE user_notification (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    owner_id uuid NOT NULL REFERENCES customer_account ON DELETE CASCADE,
    category varchar(32) NOT NULL,
    event_type varchar(48) NOT NULL,
    channel_id varchar(40) NOT NULL DEFAULT 'general_updates',
    title varchar(120) NOT NULL,
    body varchar(320) NOT NULL,
    deep_link varchar(256),
    reference_id uuid,
    reference_code varchar(32),
    metadata jsonb,
    read_at timestamptz,
    created_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX user_notification_owner_idx ON user_notification (owner_id, id DESC);

CREATE TABLE user_notification_push (
    session_id uuid NOT NULL REFERENCES notification_device ON DELETE CASCADE,
    notification_id bigint NOT NULL REFERENCES user_notification ON DELETE CASCADE,
    run_at timestamptz NOT NULL DEFAULT now(),
    attempt int NOT NULL DEFAULT 0 CHECK (attempt >= 0),
    lease uuid,
    PRIMARY KEY (session_id, notification_id)
);
CREATE INDEX user_notification_push_due_idx ON user_notification_push (run_at, notification_id);

-- 4. Scalable Gift Me tables (category-agnostic core + encrypted category payload)
CREATE TABLE gift_order (
    id uuid PRIMARY KEY,
    gift_code varchar(20) NOT NULL UNIQUE,
    category varchar(32) NOT NULL,
    sender_id uuid NOT NULL REFERENCES customer_account,
    sender_name varchar(80) NOT NULL,
    recipient_phone varchar(13) NOT NULL CHECK (recipient_phone ~ '^[+]91[6-9][0-9]{9}$'),
    recipient_name varchar(80) NOT NULL,
    occasion varchar(40),
    encrypted_message bytea,
    encrypted_details bytea NOT NULL,
    summary_json jsonb NOT NULL,
    amount_minor bigint NOT NULL CHECK (amount_minor BETWEEN 100 AND 5000000),
    payment_id uuid NOT NULL UNIQUE REFERENCES payment,
    status varchar(24) NOT NULL CHECK (status IN (
        'PAYMENT_PENDING','READY_TO_CLAIM','CLAIMED','FULFILLING','FULFILLED',
        'FAILED','EXPIRED','CANCELLED','REFUND_PENDING','REFUNDED')),
    claimed_by uuid REFERENCES customer_account,
    claimed_at timestamptz,
    claim_idempotency_key varchar(128),
    expires_at timestamptz NOT NULL,
    reminder_sent_at timestamptz,
    fulfilled_at timestamptz,
    last_error varchar(120),
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX gift_order_sender_idx ON gift_order (sender_id, created_at DESC, id DESC);
CREATE INDEX gift_order_recipient_idx ON gift_order (recipient_phone, status, expires_at DESC);
CREATE INDEX gift_order_claimed_by_idx ON gift_order (claimed_by, created_at DESC) WHERE claimed_by IS NOT NULL;
CREATE INDEX gift_order_expiry_idx ON gift_order (expires_at) WHERE status = 'READY_TO_CLAIM';

CREATE TABLE gift_event (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    gift_id uuid NOT NULL REFERENCES gift_order ON DELETE CASCADE,
    actor_id uuid REFERENCES customer_account,
    event_type varchar(48) NOT NULL,
    detail varchar(160),
    created_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX gift_event_gift_idx ON gift_event (gift_id, id DESC);

-- 5. Transactional WhatsApp dispatch outbox (Meta Cloud API)
CREATE TABLE whatsapp_dispatch (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    gift_id uuid REFERENCES gift_order ON DELETE CASCADE,
    recipient_phone varchar(13) NOT NULL,
    template_name varchar(64) NOT NULL,
    language_code varchar(16) NOT NULL DEFAULT 'en',
    payload_json jsonb NOT NULL,
    status varchar(16) NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING','SENT','FAILED','SKIPPED')),
    attempt int NOT NULL DEFAULT 0 CHECK (attempt >= 0),
    run_at timestamptz NOT NULL DEFAULT now(),
    lease uuid,
    provider_message_id varchar(128),
    last_error varchar(256),
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX whatsapp_dispatch_due_idx ON whatsapp_dispatch (run_at, id) WHERE status = 'PENDING';
