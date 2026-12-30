package com.sparta.account.feedback;

import java.util.Optional;
import java.util.UUID;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * The feedback table's writes (V11, ACC-19, ACC-20), in SQL. A submit's run in the caller's transaction (MANDATORY):
 * the lock, the insert and the count of one submit are one transaction, so the limit holds under simultaneous submits
 * (FR-FB-03). The Super Admin's reads are {@link FeedbackQueries}.
 */
@Repository
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
public class FeedbackStore {

    /**
     * One feedback item as the customer sent it, after the rules.
     *
     * @param clientRequestId the request's idempotencyKey
     * @param severity        a problem's, else null
     * @param priority        an improvement's, else null
     * @param rating          1 to 5, or null
     */
    public record NewFeedback(UUID customerId, UUID clientRequestId, String type, String category, String severity,
            String priority, String title, String description, Integer rating) {

        @Override
        public String toString() {   // never the title or the description: private, never logged
            return "NewFeedback[customerId=" + customerId + ", type=" + type + ", category=" + category + "]";
        }
    }

    private final JdbcTemplate sql;

    public FeedbackStore(JdbcTemplate sql) {
        this.sql = sql;
    }

    /**
     * The customer's submits go one at a time until the transaction ends (pg_advisory_xact_lock): the count and the
     * insert of one see every other's committed row.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void lockCustomer(UUID customerId) {
        sql.queryForObject("SELECT 1 FROM pg_advisory_xact_lock(hashtext('feedback:' || ?))", Integer.class,
                customerId.toString());
    }

    /**
     * The new item, status NEW, or nothing when the customer already sent this idempotencyKey (a double click).
     *
     * @return the new id, or empty for a repeat
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public Optional<UUID> insert(UUID id, NewFeedback item) {
        return sql.query("INSERT INTO feedback (id, customer_id, client_request_id, type, category, severity, "
                + "priority, title, description, rating) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?) "
                + "ON CONFLICT ON CONSTRAINT feedback_customer_request_uk DO NOTHING RETURNING id",
                (row, n) -> row.getObject("id", UUID.class), id, item.customerId(), item.clientRequestId(),
                item.type(), item.category(), item.severity(), item.priority(), item.title(), item.description(),
                item.rating()).stream().findFirst();
    }

    /** The item a customer sent with this idempotencyKey. */
    public Optional<UUID> find(UUID customerId, UUID clientRequestId) {
        return sql.query("SELECT id FROM feedback WHERE customer_id = ? AND client_request_id = ?",
                (row, n) -> row.getObject("id", UUID.class), customerId, clientRequestId).stream().findFirst();
    }

    /**
     * MarkFeedbackReviewed (ACC-20, FR-FB-05): NEW becomes REVIEWED, with the time. Only a NEW item changes, so a
     * repeat, or a second admin at the same time, changes nothing. One statement: no transaction needed. The trigger
     * sets updated_at.
     *
     * @return true when this call changed the item; false when it was already REVIEWED or doesn't exist
     */
    public boolean markReviewed(UUID id) {
        return sql.update("UPDATE feedback SET status = 'REVIEWED', reviewed_at = now(), version = version + 1 "
                + "WHERE id = ? AND status = 'NEW'", id) == 1;
    }

    /** The customer's items of the last 24 hours (rolling: no time zone question), but this one. */
    @Transactional(propagation = Propagation.MANDATORY)
    public int countLastDay(UUID customerId, UUID except) {
        Integer count = sql.queryForObject("SELECT count(*) FROM feedback WHERE customer_id = ? AND id <> ? "
                + "AND created_at > now() - interval '24 hours'", Integer.class, customerId, except);
        return count == null ? 0 : count;
    }
}
