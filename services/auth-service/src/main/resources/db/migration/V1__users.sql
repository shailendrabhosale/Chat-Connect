-- P2.C1 (ADR-025). Owned and written only by auth-service (I7).
-- Invariants live in the schema, not just in code (MP §6).
CREATE TABLE users (
    id         uuid        PRIMARY KEY,
    email      text        NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT users_email_key       UNIQUE (email),
    CONSTRAINT users_email_lowercase CHECK (email = lower(email)),
    CONSTRAINT users_email_length    CHECK (char_length(email) BETWEEN 3 AND 254),
    -- UUIDv7: version nibble 7, RFC 4122/9562 variant (10xx).
    CONSTRAINT users_id_uuidv7       CHECK (substr(id::text, 15, 1) = '7'
                                            AND substr(id::text, 20, 1) IN ('8', '9', 'a', 'b'))
);
