-- Run as the schema owner after Flyway applies migrations.
-- mobilepay_runtime is a deployment-provisioned, non-owner LOGIN role.
REVOKE CREATE ON SCHEMA public FROM PUBLIC;
GRANT USAGE ON SCHEMA public TO mobilepay_runtime;

GRANT SELECT, INSERT ON customer_account TO mobilepay_runtime;
GRANT UPDATE (password_hash, email_verified_at) ON customer_account TO mobilepay_runtime;
GRANT SELECT, INSERT, UPDATE, DELETE ON auth_session, auth_token TO mobilepay_runtime;
GRANT SELECT, INSERT, DELETE ON recovery_token TO mobilepay_runtime;
GRANT SELECT, INSERT, UPDATE, DELETE ON recovery_mail TO mobilepay_runtime;
GRANT SELECT, INSERT ON bill_context TO mobilepay_runtime;
GRANT UPDATE (encrypted_context) ON bill_context TO mobilepay_runtime;
GRANT SELECT, INSERT ON payment TO mobilepay_runtime;
GRANT UPDATE (status, order_id, capture_id, provider_reference, network_reference, provider_debit_minor,
    refund_id, last_issue, encrypted_target, updated_at) ON payment TO mobilepay_runtime;
GRANT SELECT, INSERT, UPDATE ON payment_work, outbox_event, bill_complaint,
    reconciliation_issue, receipt_archive TO mobilepay_runtime;
GRANT SELECT, INSERT ON webhook_delivery, audit_event, ledger_journal, settlement_evidence TO mobilepay_runtime;
GRANT SELECT ON ledger_posting TO mobilepay_runtime;
GRANT USAGE ON SEQUENCE outbox_event_id_seq, audit_event_id_seq TO mobilepay_runtime;

GRANT SELECT, INSERT ON payment_notification_read TO mobilepay_runtime;
GRANT SELECT, INSERT, UPDATE, DELETE ON notification_device, notification_push TO mobilepay_runtime;

GRANT SELECT ON admin_staff TO mobilepay_runtime;
GRANT INSERT (issuer, subject, role) ON admin_staff TO mobilepay_runtime;
GRANT UPDATE (role, enabled, revision, updated_at) ON admin_staff TO mobilepay_runtime;
GRANT SELECT, INSERT, UPDATE ON admin_complaint_review TO mobilepay_runtime;
GRANT UPDATE (orders_restricted, order_restriction_revision) ON customer_account TO mobilepay_runtime;

GRANT UPDATE (phone, email) ON customer_account TO mobilepay_runtime;
GRANT SELECT, INSERT, UPDATE, DELETE ON phone_challenge TO mobilepay_runtime;

GRANT SELECT, INSERT ON cashfree_dispute TO mobilepay_runtime;
GRANT UPDATE (status, phase, reason, updated_at, respond_by) ON cashfree_dispute TO mobilepay_runtime;
