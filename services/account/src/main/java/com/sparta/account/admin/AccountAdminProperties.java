package com.sparta.account.admin;

import org.springframework.boot.context.properties.ConfigurationProperties;

import com.sparta.platform.conventions.PageArgs;

/**
 * The Super Admin's settings of contracts/config/config-catalogue.yaml: account.admin-list.* (ACC-13) and
 * account.suspension.* (ACC-14). No value is
 * written here: the default comes from the catalogue, an environment variable overrides it. A missing or wrong value
 * stops start-up with a message naming the setting.
 */
@ConfigurationProperties("sparta.account")
public record AccountAdminProperties(AdminList adminList, Suspension suspension) {

    /** users.suspension_reason and action_log.reason are varchar(500): a longer reason can't be stored. */
    static final int REASON_COLUMN = 500;

    public AccountAdminProperties {
        Integer size = adminList == null ? null : adminList.pageSize();
        if (size == null || size < 1 || size > PageArgs.MAX_PAGE_SIZE) {
            throw new IllegalArgumentException("setting sparta.account.admin-list.page-size must be a number from 1 to "
                    + PageArgs.MAX_PAGE_SIZE + ", not " + size);
        }
        Integer reason = suspension == null ? null : suspension.reasonMaxLength();
        if (reason == null || reason < 1 || reason > REASON_COLUMN) {
            throw new IllegalArgumentException("setting sparta.account.suspension.reason-max-length must be a number "
                    + "from 1 to " + REASON_COLUMN + ", not " + reason);
        }
    }

    /** admin-list.*: page-size is the page size of the Customers and Vendors pages when none is asked for (§5.15). */
    public record AdminList(Integer pageSize) {
    }

    /** suspension.*: reason-max-length is the longest suspension reason, in characters (FR-CM-04). */
    public record Suspension(Integer reasonMaxLength) {
    }
}
