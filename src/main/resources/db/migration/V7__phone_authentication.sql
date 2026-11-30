ALTER TABLE customer_account
    ALTER COLUMN email DROP NOT NULL,
    ALTER COLUMN password_hash DROP NOT NULL,
    ADD COLUMN phone varchar(13) UNIQUE CHECK (phone ~ '^[+]91[6-9][0-9]{9}$'),
    ADD CONSTRAINT customer_login_identity CHECK (phone IS NOT NULL OR (email IS NOT NULL AND password_hash IS NOT NULL));

-- The target is assigned to the account only after its owner proves control of the inbox.
ALTER TABLE recovery_token ADD COLUMN target_email varchar(254);

CREATE TABLE phone_challenge (
    phone varchar(13) PRIMARY KEY,
    pending_id uuid,
    challenge_id uuid UNIQUE,
    link_session uuid,
    code_mac char(64),
    attempts_left smallint NOT NULL DEFAULT 0 CHECK (attempts_left BETWEEN 0 AND 3),
    expires_at timestamptz NOT NULL,
    touched_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX phone_challenge_cleanup ON phone_challenge(touched_at);
