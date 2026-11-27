CREATE TABLE customer_account (
    id uuid PRIMARY KEY,
    email varchar(254) NOT NULL UNIQUE,
    password_hash varchar(512) NOT NULL,
    display_name varchar(80) NOT NULL,
    email_verified_at timestamptz,
    role varchar(12) NOT NULL DEFAULT 'USER' CHECK (role IN ('USER','ADMIN')),
    created_at timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE auth_session (
    id uuid PRIMARY KEY,
    owner_id uuid NOT NULL REFERENCES customer_account,
    device_name varchar(80) NOT NULL,
    expires_at timestamptz NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now(),
    revoked_at timestamptz
);
CREATE INDEX auth_session_owner_idx ON auth_session (owner_id, created_at DESC);

CREATE TABLE auth_token (
    hash char(64) PRIMARY KEY,
    session_id uuid NOT NULL REFERENCES auth_session ON DELETE CASCADE,
    kind varchar(8) NOT NULL CHECK (kind IN ('ACCESS', 'REFRESH')),
    expires_at timestamptz NOT NULL,
    used_at timestamptz
);
CREATE INDEX auth_token_session_idx ON auth_token (session_id);

CREATE TABLE recovery_token (
    hash char(64) PRIMARY KEY,
    owner_id uuid NOT NULL REFERENCES customer_account,
    purpose varchar(8) NOT NULL CHECK (purpose IN ('RESET','VERIFY')),
    expires_at timestamptz NOT NULL
);
CREATE INDEX recovery_token_owner_idx ON recovery_token (owner_id);

CREATE TABLE bill_context (
    id uuid PRIMARY KEY,
    owner_id uuid NOT NULL REFERENCES customer_account,
    biller_id varchar(80) NOT NULL,
    encrypted_context bytea,
    amount_minor bigint CHECK (amount_minor >= 0),
    minimum_minor bigint CHECK (minimum_minor >= 0),
    manual_amount boolean NOT NULL,
    expires_at timestamptz NOT NULL,
    UNIQUE (id, owner_id)
);
CREATE INDEX bill_context_expiry_idx ON bill_context (expires_at);

CREATE TABLE payment (
    id uuid PRIMARY KEY,
    owner_id uuid NOT NULL REFERENCES customer_account,
    kind varchar(10) NOT NULL CHECK (kind IN ('PREPAID','DTH','BBPS')),
    idempotency_key varchar(128) NOT NULL,
    request_hash char(64) NOT NULL,
    bill_context_id uuid UNIQUE REFERENCES bill_context,
    amount_minor bigint NOT NULL CHECK (amount_minor BETWEEN 100 AND 20000000),
    encrypted_target bytea,
    checkout_expires_at timestamptz NOT NULL,
    status varchar(24) NOT NULL CHECK (status IN (
        'CREATED','PENDING_PAYMENT','EXPIRED','REJECTED','FUNDED','PROCESSING','PENDING_PROVIDER',
        'UNKNOWN_PROVIDER','SUCCESS','FAILED','REVERSED','REFUND_PENDING','REFUNDED')),
    order_id varchar(80) UNIQUE,
    capture_id varchar(80) UNIQUE,
    provider_reference varchar(128) UNIQUE,
    network_reference varchar(128),
    provider_debit_minor bigint CHECK (provider_debit_minor >= 0),
    refund_id varchar(80) UNIQUE,
    last_issue varchar(64),
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    UNIQUE (owner_id, idempotency_key),
    UNIQUE (id, owner_id),
    FOREIGN KEY (bill_context_id, owner_id) REFERENCES bill_context (id, owner_id),
    CHECK ((kind = 'BBPS') = (bill_context_id IS NOT NULL)),
    CHECK (kind = 'BBPS' OR (amount_minor % 100 = 0 AND amount_minor <= 5000000)),
    CHECK (capture_id IS NULL OR order_id IS NOT NULL),
    CHECK (status NOT IN ('FUNDED','PROCESSING','PENDING_PROVIDER','UNKNOWN_PROVIDER',
           'SUCCESS','FAILED','REVERSED','REFUND_PENDING','REFUNDED') OR capture_id IS NOT NULL)
);
CREATE INDEX payment_owner_history_idx ON payment (owner_id, created_at DESC, id DESC);

CREATE FUNCTION enforce_payment_transition() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF (NEW.id, NEW.owner_id, NEW.kind, NEW.idempotency_key, NEW.request_hash, NEW.bill_context_id,
        NEW.amount_minor, NEW.checkout_expires_at, NEW.created_at)
        IS DISTINCT FROM (OLD.id, OLD.owner_id, OLD.kind, OLD.idempotency_key, OLD.request_hash, OLD.bill_context_id,
        OLD.amount_minor, OLD.checkout_expires_at, OLD.created_at) OR
        (OLD.order_id IS NOT NULL AND NEW.order_id IS DISTINCT FROM OLD.order_id) OR
        (OLD.capture_id IS NOT NULL AND NEW.capture_id IS DISTINCT FROM OLD.capture_id) OR
        (OLD.provider_reference IS NOT NULL AND NEW.provider_reference IS DISTINCT FROM OLD.provider_reference) OR
        (OLD.network_reference IS NOT NULL AND NEW.network_reference IS DISTINCT FROM OLD.network_reference) OR
        (OLD.refund_id IS NOT NULL AND NEW.refund_id IS DISTINCT FROM OLD.refund_id) OR
        (OLD.provider_debit_minor IS NOT NULL AND NEW.provider_debit_minor IS DISTINCT FROM OLD.provider_debit_minor) OR
        (NEW.encrypted_target IS NOT NULL AND NEW.encrypted_target IS DISTINCT FROM OLD.encrypted_target) THEN
        RAISE EXCEPTION 'Immutable payment details' USING ERRCODE = '23514';
    END IF;
    IF NEW.status = OLD.status OR
       (OLD.status = 'CREATED' AND NEW.status IN ('PENDING_PAYMENT','EXPIRED','REJECTED')) OR
       (OLD.status = 'PENDING_PAYMENT' AND NEW.status IN ('FUNDED','EXPIRED')) OR
       (OLD.status = 'EXPIRED' AND NEW.status = 'FUNDED') OR
       (OLD.status = 'FUNDED' AND NEW.status IN ('PROCESSING','FAILED')) OR
       (OLD.status IN ('PROCESSING','PENDING_PROVIDER','UNKNOWN_PROVIDER') AND
        NEW.status IN ('PENDING_PROVIDER','UNKNOWN_PROVIDER','SUCCESS','FAILED','REVERSED')) OR
       (OLD.status = 'SUCCESS' AND NEW.status = 'REVERSED') OR
       (OLD.status IN ('FAILED','REVERSED') AND NEW.status = 'REFUND_PENDING') OR
       (OLD.status = 'REFUND_PENDING' AND NEW.status = 'REFUNDED') THEN
        RETURN NEW;
    END IF;
    RAISE EXCEPTION 'Invalid payment status transition' USING ERRCODE = '23514';
END $$;
CREATE TRIGGER payment_status_guard BEFORE UPDATE ON payment
    FOR EACH ROW EXECUTE FUNCTION enforce_payment_transition();

CREATE TABLE payment_work (
    payment_id uuid PRIMARY KEY REFERENCES payment,
    stage varchar(32) NOT NULL CHECK (stage IN (
        'CREATE_ORDER','LOOKUP_ORDER','CHECK_CAPTURE','SEND_PROVIDER','CHECK_PROVIDER',
        'START_REFUND','CHECK_REFUND','DONE','REVIEW')),
    run_at timestamptz NOT NULL,
    attempt integer NOT NULL DEFAULT 0 CHECK (attempt >= 0),
    lease_token uuid,
    lease_until timestamptz,
    CHECK ((lease_token IS NULL) = (lease_until IS NULL))
);
CREATE INDEX payment_work_due_idx ON payment_work (run_at, payment_id)
    WHERE stage NOT IN ('DONE','REVIEW');

CREATE TABLE outbox_event (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    payment_id uuid NOT NULL REFERENCES payment,
    event_type varchar(32) NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now(),
    run_at timestamptz NOT NULL DEFAULT now(),
    published_at timestamptz,
    lease_token uuid,
    attempt integer NOT NULL DEFAULT 0
);
CREATE INDEX outbox_due_idx ON outbox_event (run_at, id) WHERE published_at IS NULL;

CREATE TABLE webhook_delivery (
    source varchar(20) NOT NULL,
    delivery_id varchar(128) NOT NULL,
    received_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (source, delivery_id)
);

CREATE TABLE audit_event (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    actor_id uuid REFERENCES customer_account,
    subject_id uuid,
    action varchar(64) NOT NULL,
    occurred_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX audit_subject_idx ON audit_event (subject_id, id DESC);

-- Each journal row creates exactly one debit and one credit of the same amount in INR.
CREATE TABLE ledger_journal (
    payment_id uuid NOT NULL REFERENCES payment,
    event_type varchar(32) NOT NULL,
    debit_account varchar(80) NOT NULL,
    credit_account varchar(80) NOT NULL,
    amount_minor bigint NOT NULL CHECK (amount_minor > 0),
    booked_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (payment_id, event_type),
    CHECK (debit_account <> credit_account)
);
CREATE VIEW ledger_posting AS
SELECT payment_id, event_type, debit_account AS account, amount_minor AS signed_minor, booked_at
FROM ledger_journal
UNION ALL
SELECT payment_id, event_type, credit_account, -amount_minor, booked_at
FROM ledger_journal;

CREATE FUNCTION reject_immutable_change() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'Immutable record' USING ERRCODE = '23514';
END $$;
CREATE TRIGGER ledger_immutable BEFORE UPDATE OR DELETE OR TRUNCATE ON ledger_journal
    FOR EACH STATEMENT EXECUTE FUNCTION reject_immutable_change();
CREATE TRIGGER audit_immutable BEFORE UPDATE OR DELETE OR TRUNCATE ON audit_event
    FOR EACH STATEMENT EXECUTE FUNCTION reject_immutable_change();

CREATE TABLE reconciliation_issue (
    payment_id uuid NOT NULL REFERENCES payment,
    code varchar(64) NOT NULL,
    first_seen_at timestamptz NOT NULL DEFAULT now(),
    last_seen_at timestamptz NOT NULL DEFAULT now(),
    resolved_at timestamptz,
    PRIMARY KEY (payment_id, code)
);
CREATE INDEX reconciliation_open_idx ON reconciliation_issue (first_seen_at, payment_id) WHERE resolved_at IS NULL;

CREATE TABLE bill_complaint (
    id uuid PRIMARY KEY,
    payment_id uuid NOT NULL REFERENCES payment,
    owner_id uuid NOT NULL REFERENCES customer_account,
    idempotency_key varchar(128) NOT NULL,
    request_hash char(64) NOT NULL,
    complaint_type varchar(32) NOT NULL,
    status varchar(16) NOT NULL CHECK (status IN ('SUBMITTING','REGISTERED','UNKNOWN','REJECTED')),
    provider_complaint_id varchar(128) UNIQUE,
    created_at timestamptz NOT NULL DEFAULT now(),
    UNIQUE (owner_id, idempotency_key),
    FOREIGN KEY (payment_id, owner_id) REFERENCES payment (id, owner_id)
);

CREATE TABLE recovery_mail (
    id uuid PRIMARY KEY,
    encrypted_message bytea NOT NULL,
    expires_at timestamptz NOT NULL,
    run_at timestamptz NOT NULL DEFAULT now(),
    attempt integer NOT NULL DEFAULT 0
);
CREATE INDEX recovery_mail_due_idx ON recovery_mail (run_at);

CREATE TABLE settlement_evidence (
    source varchar(12) NOT NULL CHECK (source IN ('GATEWAY','PROVIDER','BANK')),
    evidence_id varchar(128) NOT NULL,
    payment_id uuid NOT NULL,
    status varchar(16) NOT NULL CHECK (status IN ('CAPTURED','DEBITED','REFUNDED','SETTLED')),
    external_reference varchar(128) NOT NULL,
    amount_minor bigint NOT NULL CHECK (amount_minor > 0),
    occurred_at timestamptz NOT NULL,
    imported_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (source, evidence_id)
);
CREATE INDEX settlement_payment_idx ON settlement_evidence (payment_id, source, status);
CREATE TRIGGER evidence_immutable BEFORE UPDATE OR DELETE OR TRUNCATE ON settlement_evidence
    FOR EACH STATEMENT EXECUTE FUNCTION reject_immutable_change();

CREATE TABLE receipt_archive (
    payment_id uuid PRIMARY KEY REFERENCES payment,
    encrypted_receipt bytea,
    run_at timestamptz NOT NULL DEFAULT now(),
    attempt integer NOT NULL DEFAULT 0,
    lease_token uuid,
    archived_at timestamptz,
    cloud_asset_id varchar(120)
);
CREATE INDEX receipt_archive_due_idx ON receipt_archive (run_at, payment_id)
    WHERE archived_at IS NULL AND attempt < 8;
