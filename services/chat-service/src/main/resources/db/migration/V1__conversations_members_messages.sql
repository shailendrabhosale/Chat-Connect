-- P3.C1 (ADR-007, ADR-008), approved 2026-12-07. Owned and written only by chat-service (I7).
-- User ids come from auth-service and are stored, never joined (no cross-database FKs).
-- Invariants live in the schema (MP §6), including I2's gapless per-conversation seq.

CREATE TABLE conversations (
    id              uuid        PRIMARY KEY,
    kind            text        NOT NULL,
    title           text,
    created_by      uuid        NOT NULL,
    created_at      timestamptz NOT NULL DEFAULT now(),
    -- I2: the conversation's counter, the only source of seq. Advanced in the send transaction.
    last_seq        bigint      NOT NULL DEFAULT 0,
    last_message_at timestamptz,
    CONSTRAINT conversations_kind     CHECK (kind IN ('direct', 'group')),
    CONSTRAINT conversations_title    CHECK (title IS NULL OR (kind = 'group' AND char_length(title) BETWEEN 1 AND 100)),
    CONSTRAINT conversations_last_seq CHECK (last_seq >= 0),
    CONSTRAINT conversations_id_uuidv7 CHECK (substr(id::text, 15, 1) = '7'
                                              AND substr(id::text, 20, 1) IN ('8', '9', 'a', 'b'))
) WITH (fillfactor = 80); -- room for HOT updates: last_seq changes on every message and is not indexed

CREATE TABLE members (
    conversation_id uuid        NOT NULL REFERENCES conversations (id),
    user_id         uuid        NOT NULL,
    role            text        NOT NULL DEFAULT 'member',
    last_read_seq   bigint      NOT NULL DEFAULT 0,
    joined_at       timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (conversation_id, user_id),
    CONSTRAINT members_role          CHECK (role IN ('owner', 'admin', 'member')),
    CONSTRAINT members_last_read_seq CHECK (last_read_seq >= 0)
);
-- "my conversations" (P3.C4); membership checks use the primary key.
CREATE INDEX members_user_idx ON members (user_id);

CREATE TABLE messages (
    conversation_id uuid        NOT NULL REFERENCES conversations (id),
    seq             bigint      NOT NULL,
    sender_id       uuid        NOT NULL,
    client_msg_id   uuid        NOT NULL,
    body            text        NOT NULL,
    created_at      timestamptz NOT NULL DEFAULT now(), -- server time; never used for ordering (I2)
    -- G1: identity = (conversation, seq); history pages are one range of this index.
    PRIMARY KEY (conversation_id, seq),
    -- G3 / I1: a retry with the same clientMsgId by the same sender is a replay, never a new message.
    CONSTRAINT messages_idempotency_key UNIQUE (conversation_id, sender_id, client_msg_id),
    CONSTRAINT messages_seq_positive    CHECK (seq >= 1),
    CONSTRAINT messages_body_size       CHECK (octet_length(body) BETWEEN 1 AND 4096),
    CONSTRAINT messages_client_msg_id_uuidv7 CHECK (substr(client_msg_id::text, 15, 1) = '7'
                                                    AND substr(client_msg_id::text, 20, 1) IN ('8', '9', 'a', 'b'))
);

-- ADR-008 enforcement. Together these make "seq is gapless, starts at 1, comes only from the
-- counter, and is never reused" a database invariant, not a code convention:
--   (1) last_seq only ever advances by exactly 1;
--   (2) every advance has its message by COMMIT (deferred);
--   (3) a message's seq is exactly the conversation's just-advanced counter;
--   (4) messages keep their identity and are never deleted (repair = soft-delete, later).

CREATE FUNCTION conversations_seq_step() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.last_seq <> OLD.last_seq + 1 THEN
        RAISE EXCEPTION 'conversations_seq_step: last_seq of % may only advance by 1 (% -> %)',
            OLD.id, OLD.last_seq, NEW.last_seq USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER conversations_seq_step BEFORE UPDATE OF last_seq ON conversations
    FOR EACH ROW WHEN (NEW.last_seq IS DISTINCT FROM OLD.last_seq)
    EXECUTE FUNCTION conversations_seq_step();

CREATE FUNCTION conversations_seq_has_message() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM messages WHERE conversation_id = NEW.id AND seq = NEW.last_seq) THEN
        RAISE EXCEPTION 'conversations_seq_gapless: conversation % advanced to seq % without its message',
            NEW.id, NEW.last_seq USING ERRCODE = 'check_violation';
    END IF;
    RETURN NULL;
END $$;
CREATE CONSTRAINT TRIGGER conversations_seq_gapless AFTER UPDATE OF last_seq ON conversations
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW WHEN (NEW.last_seq IS DISTINCT FROM OLD.last_seq)
    EXECUTE FUNCTION conversations_seq_has_message();

CREATE FUNCTION messages_seq_from_counter() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    counter bigint;
BEGIN
    SELECT last_seq INTO counter FROM conversations WHERE id = NEW.conversation_id;
    IF counter IS DISTINCT FROM NEW.seq THEN
        RAISE EXCEPTION 'messages_seq_from_counter: seq % in conversation % is not its just-advanced counter (%)',
            NEW.seq, NEW.conversation_id, counter USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER messages_seq_from_counter BEFORE INSERT ON messages
    FOR EACH ROW EXECUTE FUNCTION messages_seq_from_counter();

CREATE FUNCTION messages_immutable_identity() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'messages_no_delete: messages are never deleted (seq would gap); soft-delete instead'
            USING ERRCODE = 'check_violation';
    END IF;
    RAISE EXCEPTION 'messages_immutable_identity: conversation_id, seq, sender_id and client_msg_id never change'
        USING ERRCODE = 'check_violation';
END $$;
CREATE TRIGGER messages_immutable_identity BEFORE UPDATE OF conversation_id, seq, sender_id, client_msg_id ON messages
    FOR EACH ROW EXECUTE FUNCTION messages_immutable_identity();
CREATE TRIGGER messages_no_delete BEFORE DELETE ON messages
    FOR EACH ROW EXECUTE FUNCTION messages_immutable_identity();
