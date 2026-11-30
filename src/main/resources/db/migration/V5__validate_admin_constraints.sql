SET LOCAL lock_timeout = '5s';

ALTER TABLE audit_event VALIDATE CONSTRAINT audit_staff_actor_fk;
ALTER TABLE audit_event VALIDATE CONSTRAINT audit_reason_code;
ALTER TABLE audit_event VALIDATE CONSTRAINT audit_one_actor;
ALTER TABLE customer_account VALIDATE CONSTRAINT customer_order_restriction_revision;
