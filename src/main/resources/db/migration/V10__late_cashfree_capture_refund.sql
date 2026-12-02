-- Record a verified late capture directly as a pending refund without making it claimable.
CREATE OR REPLACE FUNCTION enforce_payment_transition() RETURNS trigger LANGUAGE plpgsql AS $$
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
       (OLD.status IN ('PENDING_PAYMENT','EXPIRED') AND NEW.status = 'REFUND_PENDING'
        AND NEW.capture_id IS NOT NULL AND (OLD.status = 'EXPIRED' OR OLD.checkout_expires_at <= clock_timestamp())) OR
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
