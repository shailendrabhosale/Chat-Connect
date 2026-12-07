package dev.chatconnect.chat.schema;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.chatconnect.chat.TestcontainersConfiguration;
import dev.chatconnect.chat.support.UuidV7;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * P3.C1 AT: the chat schema's constraints, including ADR-008's gapless-seq enforcement. The
 * "legitimate" send below is the minimal shape P3.C3 builds on: advance the counter, insert the
 * message with that seq, in one transaction.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@Import(TestcontainersConfiguration.class)
class ChatSchemaIT {

    @Autowired
    JdbcClient jdbc;

    @Autowired
    TransactionTemplate tx;

    private final UUID alice = UuidV7.generate();
    private final UUID bob = UuidV7.generate();

    // ---- conversations ------------------------------------------------------------------------

    @Test
    void flywayAppliedV1() {
        assertThat(jdbc.sql("SELECT version || ':' || success FROM flyway_schema_history WHERE version = '1'")
                .query(String.class).single()).isEqualTo("1:true");
    }

    @Test
    void conversationConstraints() {
        assertViolation(() -> conversation(UuidV7.generate(), "channel", null), "conversations_kind");
        assertViolation(() -> conversation(UuidV7.generate(), "direct", "a title"), "conversations_title");
        assertViolation(() -> conversation(UuidV7.generate(), "group", "x".repeat(101)), "conversations_title");
        assertViolation(() -> conversation(UUID.randomUUID(), "group", "v4 id"), "conversations_id_uuidv7");
        assertViolation(() -> jdbc.sql("INSERT INTO conversations (id, kind, created_by, last_seq) VALUES (:id, 'group', :u, -1)")
                .param("id", UuidV7.generate()).param("u", alice).update(), "conversations_last_seq");
        assertThat(conversation(UuidV7.generate(), "group", null)).as("untitled group is fine").isNotNull();
    }

    // ---- members ------------------------------------------------------------------------------

    @Test
    void memberConstraints() {
        UUID conv = conversation(UuidV7.generate(), "group", "team");
        member(conv, alice, "owner");

        assertThatThrownBy(() -> member(conv, alice, "member")).isInstanceOf(DuplicateKeyException.class);
        assertViolation(() -> member(conv, bob, "superuser"), "members_role");
        assertViolation(() -> jdbc.sql("INSERT INTO members (conversation_id, user_id, last_read_seq) VALUES (:c, :u, -1)")
                .param("c", conv).param("u", bob).update(), "members_last_read_seq");
        assertThatThrownBy(() -> member(UuidV7.generate(), bob, "member")).as("unknown conversation")
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    // ---- messages: the ordering invariant (I2, ADR-008) ---------------------------------------

    @Test
    void legitimateSendsAreGaplessFromOne() {
        UUID conv = conversation(UuidV7.generate(), "direct", null);

        List<Long> seqs = List.of(send(conv, alice, "hi"), send(conv, bob, "hey"), send(conv, alice, "how are you"));

        assertThat(seqs).containsExactly(1L, 2L, 3L);
        assertThat(lastSeq(conv)).isEqualTo(3);
        assertThat(jdbc.sql("SELECT array_agg(seq ORDER BY seq)::text FROM messages WHERE conversation_id = :c")
                .param("c", conv).query(String.class).single()).isEqualTo("{1,2,3}");
    }

    @Test
    void rawInsertBypassingTheCounterIsRejected() {
        UUID conv = conversation(UuidV7.generate(), "group", null);
        send(conv, alice, "one");

        assertViolation(() -> insertMessage(conv, 2, alice, UuidV7.generate(), "skipped the counter"),
                "messages_seq_from_counter");
        assertViolation(() -> insertMessage(conv, 5, alice, UuidV7.generate(), "way ahead"), "messages_seq_from_counter");
        assertViolation(() -> insertMessage(UuidV7.generate(), 1, alice, UuidV7.generate(), "no such conversation"),
                "messages_seq_from_counter");
    }

    @Test
    void advancingTheCounterWithoutItsMessageFailsAtCommit() {
        UUID conv = conversation(UuidV7.generate(), "group", null);
        send(conv, alice, "one");

        assertViolation(() -> tx.executeWithoutResult(s -> advance(conv)), "conversations_seq_gapless");
        assertThat(lastSeq(conv)).as("rolled back: no gap").isEqualTo(1);
    }

    @Test
    void theCounterMovesOnlyByOne() {
        UUID conv = conversation(UuidV7.generate(), "group", null);
        send(conv, alice, "one");

        assertViolation(() -> jdbc.sql("UPDATE conversations SET last_seq = last_seq + 2 WHERE id = :c").param("c", conv).update(),
                "conversations_seq_step");
        assertViolation(() -> jdbc.sql("UPDATE conversations SET last_seq = 0 WHERE id = :c").param("c", conv).update(),
                "conversations_seq_step");
    }

    @Test
    void failedDuplicateSendBurnsNoSeq() {
        UUID conv = conversation(UuidV7.generate(), "direct", null);
        UUID clientMsgId = UuidV7.generate();
        send(conv, alice, clientMsgId, "original");

        assertThatThrownBy(() -> send(conv, alice, clientMsgId, "retry")).isInstanceOf(DuplicateKeyException.class);

        assertThat(lastSeq(conv)).as("the whole send rolled back").isEqualTo(1);
        assertThat(send(conv, alice, "next")).isEqualTo(2);
    }

    @Test
    void idempotencyKeyIsPerConversationAndSender() {
        UUID conv = conversation(UuidV7.generate(), "group", null);
        UUID other = conversation(UuidV7.generate(), "group", null);
        UUID clientMsgId = UuidV7.generate();
        send(conv, alice, clientMsgId, "alice");

        assertThat(send(conv, bob, clientMsgId, "bob, same id")).as("other sender").isEqualTo(2);
        assertThat(send(other, alice, clientMsgId, "alice, other conversation")).as("other conversation").isEqualTo(1);
    }

    @Test
    void messagesKeepTheirIdentityAndAreNeverDeleted() {
        UUID conv = conversation(UuidV7.generate(), "group", null);
        send(conv, alice, "keep me");

        assertViolation(() -> jdbc.sql("UPDATE messages SET seq = 7 WHERE conversation_id = :c").param("c", conv).update(),
                "messages_immutable_identity");
        assertViolation(() -> jdbc.sql("UPDATE messages SET sender_id = :u WHERE conversation_id = :c")
                .param("u", bob).param("c", conv).update(), "messages_immutable_identity");
        assertViolation(() -> jdbc.sql("DELETE FROM messages WHERE conversation_id = :c").param("c", conv).update(),
                "messages_no_delete");
        assertThat(jdbc.sql("UPDATE messages SET body = 'edited' WHERE conversation_id = :c").param("c", conv).update())
                .as("content may change later (edits); identity may not").isEqualTo(1);
    }

    @Test
    void bodyIsOneTo4096Bytes() {
        UUID conv = conversation(UuidV7.generate(), "group", null);

        assertThat(send(conv, alice, "é".repeat(2048))).as("2048 × 2-byte chars = 4096 bytes").isEqualTo(1);
        assertViolation(() -> send(conv, alice, "é".repeat(2048) + "x"), "messages_body_size");
        assertViolation(() -> send(conv, alice, ""), "messages_body_size");
    }

    @Test
    void clientMsgIdMustBeUuidV7() {
        UUID conv = conversation(UuidV7.generate(), "group", null);

        assertViolation(() -> send(conv, alice, UUID.randomUUID(), "v4 id"), "messages_client_msg_id_uuidv7");
    }

    @Test
    void hotQueriesUseTheirIndexes() {
        String history = explain("SELECT seq, sender_id, body FROM messages "
                + "WHERE conversation_id = '01900000-0000-7000-8000-000000000000' AND seq < 100 ORDER BY seq DESC LIMIT 50");
        String replay = explain("SELECT seq FROM messages WHERE conversation_id = '01900000-0000-7000-8000-000000000000' "
                + "AND sender_id = '01900000-0000-7000-8000-000000000001' AND client_msg_id = '01900000-0000-7000-8000-000000000002'");
        String myConversations = explain("SELECT conversation_id FROM members WHERE user_id = '01900000-0000-7000-8000-000000000001'");

        assertThat(history).contains("messages_pkey");
        assertThat(replay).contains("messages_idempotency_key");
        assertThat(myConversations).contains("members_user_idx");
    }

    // ---- helpers ------------------------------------------------------------------------------

    private UUID conversation(UUID id, String kind, String title) {
        jdbc.sql("INSERT INTO conversations (id, kind, title, created_by) VALUES (:id, :kind, :title, :by)")
                .param("id", id).param("kind", kind).param("title", title).param("by", alice).update();
        return id;
    }

    private void member(UUID conv, UUID user, String role) {
        jdbc.sql("INSERT INTO members (conversation_id, user_id, role) VALUES (:c, :u, :r)")
                .param("c", conv).param("u", user).param("r", role).update();
    }

    private long send(UUID conv, UUID sender, String body) {
        return send(conv, sender, UuidV7.generate(), body);
    }

    /** Minimal legitimate send: advance the counter, insert with that seq, one transaction. */
    private long send(UUID conv, UUID sender, UUID clientMsgId, String body) {
        return tx.execute(s -> {
            long seq = advance(conv);
            insertMessage(conv, seq, sender, clientMsgId, body);
            return seq;
        });
    }

    private long advance(UUID conv) {
        return jdbc.sql("UPDATE conversations SET last_seq = last_seq + 1, last_message_at = now() WHERE id = :c RETURNING last_seq")
                .param("c", conv).query(Long.class).single();
    }

    private void insertMessage(UUID conv, long seq, UUID sender, UUID clientMsgId, String body) {
        jdbc.sql("INSERT INTO messages (conversation_id, seq, sender_id, client_msg_id, body) VALUES (:c, :s, :u, :m, :b)")
                .param("c", conv).param("s", seq).param("u", sender).param("m", clientMsgId).param("b", body).update();
    }

    private long lastSeq(UUID conv) {
        return jdbc.sql("SELECT last_seq FROM conversations WHERE id = :c").param("c", conv).query(Long.class).single();
    }

    private String explain(String sql) {
        return tx.execute(s -> {
            jdbc.sql("SET LOCAL enable_seqscan = off").update();
            return String.join("\n", jdbc.sql("EXPLAIN (COSTS OFF) " + sql).query(String.class).list());
        });
    }

    private static void assertViolation(Runnable action, String constraint) {
        assertThatThrownBy(action::run).isInstanceOf(DataIntegrityViolationException.class).hasMessageContaining(constraint);
    }
}
