package com.sparta.account.admin;

import org.springframework.boot.context.properties.ConfigurationProperties;

import com.sparta.platform.conventions.PageArgs;

/**
 * The admin lists' settings of contracts/config/config-catalogue.yaml (account.admin-list.*, ACC-13). No value is
 * written here: the default comes from the catalogue, an environment variable overrides it. A missing or wrong value
 * stops start-up with a message naming the setting.
 */
@ConfigurationProperties("sparta.account")
public record AccountAdminProperties(AdminList adminList) {

    public AccountAdminProperties {
        Integer size = adminList == null ? null : adminList.pageSize();
        if (size == null || size < 1 || size > PageArgs.MAX_PAGE_SIZE) {
            throw new IllegalArgumentException("setting sparta.account.admin-list.page-size must be a number from 1 to "
                    + PageArgs.MAX_PAGE_SIZE + ", not " + size);
        }
    }

    /** admin-list.*: page-size is the page size of the Customers and Vendors pages when none is asked for (§5.15). */
    public record AdminList(Integer pageSize) {
    }
}
