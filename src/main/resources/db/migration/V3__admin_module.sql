SET LOCAL lock_timeout = '5s';

CREATE TABLE admin_staff (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    issuer varchar(512) NOT NULL CHECK (length(issuer) > 0),
    subject varchar(255) NOT NULL CHECK (length(subject) > 0),
    role varchar(20) NOT NULL CHECK (role IN ('SECURITY_ADMIN','OPERATIONS','FINANCE','SUPPORT','AUDITOR')),
    enabled boolean NOT NULL DEFAULT true,
    revision bigint NOT NULL DEFAULT 0 CHECK (revision >= 0),
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    UNIQUE (issuer, subject)
);

ALTER TABLE admin_staff ENABLE ROW LEVEL SECURITY;
CREATE POLICY admin_staff_read ON admin_staff FOR SELECT USING (true);
CREATE POLICY admin_staff_insert ON admin_staff FOR INSERT WITH CHECK (role <> 'SECURITY_ADMIN');
CREATE POLICY admin_staff_update ON admin_staff FOR UPDATE
    USING (role <> 'SECURITY_ADMIN') WITH CHECK (role <> 'SECURITY_ADMIN');

ALTER TABLE audit_event ADD COLUMN staff_actor_id uuid, ADD COLUMN reason_code varchar(64);
ALTER TABLE audit_event
    ADD CONSTRAINT audit_staff_actor_fk FOREIGN KEY (staff_actor_id) REFERENCES admin_staff NOT VALID,
    ADD CONSTRAINT audit_reason_code CHECK (reason_code ~ '^[A-Z][A-Z0-9_]{2,63}$') NOT VALID,
    ADD CONSTRAINT audit_one_actor CHECK (actor_id IS NULL OR staff_actor_id IS NULL) NOT VALID;

ALTER TABLE customer_account
    ADD COLUMN orders_restricted boolean NOT NULL DEFAULT false,
    ADD COLUMN order_restriction_revision bigint NOT NULL DEFAULT 0,
    ADD CONSTRAINT customer_order_restriction_revision CHECK (order_restriction_revision >= 0) NOT VALID;

CREATE TABLE admin_complaint_review (
    complaint_id uuid PRIMARY KEY REFERENCES bill_complaint,
    status varchar(16) NOT NULL CHECK (status IN ('IN_REVIEW','ESCALATED','CLOSED')),
    revision bigint NOT NULL CHECK (revision > 0),
    updated_at timestamptz NOT NULL DEFAULT now()
);

CREATE INDEX admin_staff_created_idx ON admin_staff (created_at DESC, id DESC);
