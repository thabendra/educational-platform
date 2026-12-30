package com.sparta.account.vendor;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.sparta.platform.core.id.Ids;

/**
 * vendor_invites (V7, §8.6): the set-password links of vendors and the Super Admin (ACC-15, ACC-21). Only a link's
 * SHA-256 is stored; the token itself is in the email alone. A row goes SENT → USED (accepted) or SENT → EXPIRED
 * (resent, or its email failed); a SENT row past expires_at stays SENT, and every reader shows it as EXPIRED (CR-25).
 * Every change raises version (the table's trigger refuses one that does not, PLT-03).
 */
@Component
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
public class VendorInvites {

    /** The row's state (vendor_invites_status_ck). */
    public enum Status {
        SENT, USED, EXPIRED
    }

    /**
     * A link as stored.
     *
     * @param expiresAt until when a SENT link works
     */
    public record Invite(UUID id, UUID userId, Status status, Instant expiresAt) {

        /** SENT and not past its time: the only state in which the link works. */
        public boolean usableAt(Instant now) {
            return status == Status.SENT && now.isBefore(expiresAt);
        }
    }

    private final JdbcTemplate sql;

    public VendorInvites(JdbcTemplate sql) {
        this.sql = sql;
    }

    /** A new SENT link of the user, in the transaction that made the user or ends their older links. */
    @Transactional(propagation = Propagation.MANDATORY)
    public UUID add(UUID userId, String tokenHash, Instant expiresAt) {
        UUID id = Ids.newId();
        sql.update("INSERT INTO vendor_invites (id, user_id, token_hash, status, expires_at) VALUES (?, ?, ?, 'SENT', ?)",
                id, userId, tokenHash, Timestamp.from(expiresAt));
        return id;
    }

    /** Resend: every SENT link of the user stops working; how many did. */
    @Transactional(propagation = Propagation.MANDATORY)
    public int expireSent(UUID userId) {
        return sql.update("UPDATE vendor_invites SET status = 'EXPIRED', version = version + 1 "
                + "WHERE user_id = ? AND status = 'SENT'", userId);
    }

    /** Its email could not be sent: the link stops working at once (the admin resends). False if no longer SENT. */
    public boolean expire(UUID id) {
        return sql.update("UPDATE vendor_invites SET status = 'EXPIRED', version = version + 1 "
                + "WHERE id = ? AND status = 'SENT'", id) == 1;
    }

    /** The bootstrap (ACC-21): whether the user has a link that still works (SENT and not past its time). */
    public boolean hasUsable(UUID userId) {
        Boolean usable = sql.queryForObject("SELECT EXISTS (SELECT 1 FROM vendor_invites WHERE user_id = ? "
                + "AND status = 'SENT' AND expires_at > now())", Boolean.class, userId);
        return Boolean.TRUE.equals(usable);
    }

    /** Inspect: the link of this hash, as it is now; no lock. */
    public Optional<Invite> find(String tokenHash) {
        return one(sql.query("SELECT id, user_id, status, expires_at FROM vendor_invites WHERE token_hash = ?",
                VendorInvites::invite, tokenHash));
    }

    /** Accept: the link of this hash, locked until the transaction ends, so two accepts of one link run one by one. */
    @Transactional(propagation = Propagation.MANDATORY)
    public Optional<Invite> lock(String tokenHash) {
        return one(sql.query("SELECT id, user_id, status, expires_at FROM vendor_invites WHERE token_hash = ? "
                + "FOR UPDATE", VendorInvites::invite, tokenHash));
    }

    /** Accept: the locked SENT link is used up. False if it was no longer SENT. */
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean markUsed(UUID id) {
        return sql.update("UPDATE vendor_invites SET status = 'USED', used_at = now(), version = version + 1 "
                + "WHERE id = ? AND status = 'SENT'", id) == 1;
    }

    private static Optional<Invite> one(List<Invite> rows) {
        return rows.stream().findFirst();   // token_hash is unique (vendor_invites_token_hash_uk)
    }

    private static Invite invite(ResultSet row, int number) throws SQLException {
        return new Invite(row.getObject("id", UUID.class), row.getObject("user_id", UUID.class),
                Status.valueOf(row.getString("status")), row.getTimestamp("expires_at").toInstant());
    }
}
