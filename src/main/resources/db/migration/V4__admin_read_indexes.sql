SET lock_timeout = '5s';

CREATE INDEX CONCURRENTLY admin_customer_created_idx ON customer_account (created_at DESC, id DESC);
CREATE INDEX CONCURRENTLY admin_payment_created_idx ON payment (created_at DESC, id DESC);
CREATE INDEX CONCURRENTLY admin_payment_status_created_idx ON payment (status, created_at DESC, id DESC);
CREATE INDEX CONCURRENTLY admin_payment_kind_created_idx ON payment (kind, created_at DESC, id DESC);
CREATE INDEX CONCURRENTLY admin_refund_created_idx ON payment (created_at DESC, id DESC)
    WHERE status IN ('FAILED','REVERSED','REFUND_PENDING','REFUNDED');
CREATE INDEX CONCURRENTLY admin_complaint_payment_idx ON bill_complaint (payment_id, created_at DESC, id DESC);
CREATE INDEX CONCURRENTLY admin_audit_action_idx ON audit_event (action, id DESC);
CREATE INDEX CONCURRENTLY admin_evidence_payment_idx ON settlement_evidence (payment_id, source, evidence_id);
CREATE INDEX CONCURRENTLY admin_complaint_created_idx ON bill_complaint (created_at DESC, id DESC);
CREATE INDEX CONCURRENTLY admin_ledger_booked_idx ON ledger_journal (booked_at);
CREATE INDEX CONCURRENTLY audit_staff_idx ON audit_event (staff_actor_id, id DESC) WHERE staff_actor_id IS NOT NULL;

RESET lock_timeout;
