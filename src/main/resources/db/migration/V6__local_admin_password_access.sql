CREATE TABLE admin_local_credential (
    staff_id uuid PRIMARY KEY REFERENCES admin_staff,
    email varchar(254) NOT NULL UNIQUE CHECK (email = lower(email)),
    password_hash varchar(512) NOT NULL CHECK (length(password_hash) > 0),
    access_token_hash char(64) UNIQUE,
    access_expires_at timestamptz,
    access_staff_revision bigint,
    CHECK (
        (access_token_hash IS NULL AND access_expires_at IS NULL AND access_staff_revision IS NULL)
        OR (access_token_hash IS NOT NULL AND access_expires_at IS NOT NULL AND access_staff_revision IS NOT NULL)
    )
);
