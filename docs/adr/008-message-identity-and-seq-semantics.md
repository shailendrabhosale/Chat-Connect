# ADR-008: Message identity and seq semantics

- **Status:** Accepted · **approved by the owner 2026-12-07** (IRREVERSIBLE gate, MP §5: G1–G5 as recommended) · P3.C1
- **Resolves (MP §7):** Ordering promise vs mechanism → a row-locked counter + unique constraints (I1, I2).

## Context
I2 makes a per-conversation, **gapless**, monotonic `seq`, assigned in the write transaction, the only ordering truth. I1 makes retries safe replays. Everything downstream keys on this: receipts (`upToSeq`, P11), Mongo's unique `{conversationId, seq}` and the migration verifier (P13), ES doc ids `conv:seq` (P14), thread parents (P26). Changing it later means migrating stored data.

## Options (as presented at the gate)
| # | Decision | Options | Chosen |
|---|---|---|---|
| G1 | message identity | **(a) PK `(conversation_id, seq)`**; (b) surrogate UUID PK + unique `(conversation_id, seq)` | (a): history = one index range; one fewer index write on the hottest insert; it's already the downstream identity |
| G2 | counter + semantics | **(a) `conversations.last_seq` under the send txn's row lock**; (b) separate counter table; (c) `SEQUENCE` (non-transactional → gaps, violates I2); (d) `MAX+1` with retry (races) | (a) |
| G3 | idempotency key | `UNIQUE (conversation_id, sender_id, client_msg_id)` (I1); `client_msg_id` **must be UUIDv7** (DB CHECK + API validation); kept forever | as stated |
| G4 | DB topology | see ADR-007 | ADR-007 (a) |
| G5 | user references | stored as `uuid`, never joined across services (I7); existence checked via auth (P3.C2); conversation ids server-generated UUIDv7 | as stated |

## Decision: seq semantics (the contract)
- Starts at **1** and advances by **exactly 1** per committed message, assigned **inside the send transaction** (a rolled-back send uses no number).
- **A replay** (same sender + `client_msg_id`) returns the original `seq` and uses none.
- **Never reused, renumbered or deleted**: repair is a soft-delete that keeps the number. `seq` is the **only** ordering; `created_at` is server time and never sorts.
- `bigint` everywhere. `conversations` uses `fillfactor = 80` so the per-message `last_seq` update can be HOT (the column isn't indexed).

## Decision: enforcement in the schema (V1)
CHECKs: `kind`, `title` (direct → none; group ≤ 100 chars), ids and `client_msg_id` must be UUIDv7, `last_seq ≥ 0`, `seq ≥ 1`, body **1–4096 bytes** (`octet_length`), member `role` ∈ {owner, admin, member}, `last_read_seq ≥ 0`. Plus these triggers, which a CHECK cannot express:
1. `conversations_seq_step` (BEFORE UPDATE): `last_seq` only ever goes **+1**.
2. `conversations_seq_gapless` (**deferred** constraint trigger, at COMMIT): every advance has its message, so an increment without an insert can't commit.
3. `messages_seq_from_counter` (BEFORE INSERT): a message's `seq` must equal its conversation's just-advanced `last_seq`, so raw inserts that bypass the counter fail.
4. `messages_immutable_identity` / `messages_no_delete`: identity columns never change and rows are never deleted. Body edits stay possible for later.

All raise `check_violation` (23514), which Spring maps to `DataIntegrityViolationException`. The cost per send is two primary-key lookups on a row the transaction has already locked.

## Evidence (2026-12-07, `ChatSchemaIT` 13/13)
- **Gapless sends:** `1, 2, 3`, and `last_seq` = 3.
- **Each attack is rejected:**
  - a raw insert bypassing the counter (next seq, far-ahead seq, unknown conversation);
  - advancing the counter without a message (fails at commit, `last_seq` unchanged);
  - a +2 step or a decrease;
  - changing a message's seq or sender, or deleting a message.
- **A failed duplicate send burns no seq:** the whole transaction rolls back, and the next send gets 2.
- **The idempotency key is scoped:** the same `client_msg_id` is accepted from another sender or in another conversation.
- **Body limits:** 4096 bytes accepted, 4097 rejected, empty rejected. A v4 `client_msg_id` is rejected.
- **Hot queries use their indexes:** history → `messages_pkey`, replay lookup → `messages_idempotency_key`, "my conversations" → `members_user_idx`.
- **Mutation:** with every trigger removed, exactly the 4 trigger-dependent tests fail and the 9 constraint tests still pass, so the triggers are the only guard for those properties.

## Consequences
- **+** I2 is a **database invariant**, not a code convention: no code path, script or future service bug can commit a gap, a skip or a renumbering.
- **−** Per-conversation throughput is capped by one row lock (R2). P3.C5 measures it; very hot single rooms are a V6 redesign.
- **−** Bulk loads and restores must take the counter path or disable the triggers explicitly; P13's Mongo cutover needs its own equivalent (ADR-016).
- **−** The send algorithm (lock-first vs optimistic, architecture §6.2) is P3.C3's choice; both satisfy these triggers.
