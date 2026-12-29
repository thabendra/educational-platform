package com.sparta.account.admin;

import java.util.Map;
import java.util.UUID;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.sparta.account.jwt.Role;
import com.sparta.platform.core.id.Ids;

import tools.jackson.databind.json.JsonMapper;

/**
 * Writes the action_log (ACC-14, FR-CM-07, FR-VM-10, §8.6): one row per real change the Super Admin makes, in the
 * change's own transaction, so a change and its row are saved together or not at all. Append-only: nothing here
 * changes or deletes a row (the app's role has no UPDATE right on the table; ACC-23's purge deletes old rows).
 * The reason is private: it is stored, never logged.
 */
@Component
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
public class ActionLog {

    /** The actions of action_log_action_ck: ACC-14 writes the first two, ACC-15 the next two, ACC-16 the rename. */
    public enum Action { SUSPEND, REACTIVATE, CREATE_VENDOR, RESEND_INVITE, RENAME_VENDOR, REMOVE_VENDOR }

    /** Writes details as JSON: a plain mapper, as the values are only strings. */
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final JdbcTemplate jdbc;

    public ActionLog(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Adds one row, in the caller's transaction.
     *
     * @param actorId    the Super Admin
     * @param targetRole CUSTOMER or VENDOR (action_log_target_role_ck)
     * @param reason     the suspension's reason, or null
     * @return the row's id
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public UUID add(UUID actorId, UUID targetId, Role targetRole, Action action, String reason) {
        return add(actorId, targetId, targetRole, action, reason, null);
    }

    /**
     * Adds one row with its details (jsonb), in the caller's transaction: a rename's {oldName, newName} (ACC-16),
     * which the Action log page shows (ACC-18).
     *
     * @param details the row's details, or null for none
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public UUID add(UUID actorId, UUID targetId, Role targetRole, Action action, String reason,
            Map<String, String> details) {
        UUID id = Ids.newId();
        jdbc.update("INSERT INTO action_log (id, actor_id, target_id, target_role, action, reason, details) "
                + "VALUES (?, ?, ?, ?, ?, ?, ?::jsonb)", id, actorId, targetId, targetRole.name(), action.name(),
                reason, details == null ? null : JSON.writeValueAsString(details));
        return id;
    }
}
