package com.sparta.account.admin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

/**
 * account.admin-list.page-size: 1 to 100 (PageArgs' maximum); account.suspension.reason-max-length: 1 to 500 (the
 * columns' size). Else start-up stops naming the setting.
 */
class AccountAdminPropertiesTest {

    @Test
    void aSizeFromOneToOneHundredIsKept() {
        assertThat(settings(20, 500).adminList().pageSize())
                .isEqualTo(20);
        assertThat(settings(1, 500).adminList().pageSize())
                .isEqualTo(1);
        assertThat(settings(100, 500).adminList().pageSize())
                .isEqualTo(100);
    }

    @Test
    void aMissingOrWrongSizeIsNamed() {
        for (Integer size : new Integer[] {null, 0, -1, 101}) {
            assertThatThrownBy(() -> settings(size, 500))
                    .hasMessageContaining("sparta.account.admin-list.page-size");
        }
        assertThatThrownBy(() -> new AccountAdminProperties(null, SUSPENSION))
                .hasMessageContaining("sparta.account.admin-list.page-size");
    }

    static final AccountAdminProperties.Suspension SUSPENSION = new AccountAdminProperties.Suspension(500);

    @Test
    void aReasonLengthFromOneTo500IsKept() {
        assertThat(settings(20, 500).suspension().reasonMaxLength()).isEqualTo(500);
        assertThat(settings(20, 1).suspension().reasonMaxLength()).isEqualTo(1);
    }

    @Test
    void aMissingOrWrongReasonLengthIsNamed() {
        for (Integer length : new Integer[] {null, 0, 501}) {
            assertThatThrownBy(() -> settings(20, length))
                    .hasMessageContaining("sparta.account.suspension.reason-max-length");
        }
        assertThatThrownBy(() -> new AccountAdminProperties(new AccountAdminProperties.AdminList(20), null))
                .hasMessageContaining("sparta.account.suspension.reason-max-length");
    }

    static AccountAdminProperties settings(Integer pageSize, Integer reasonMaxLength) {
        return new AccountAdminProperties(new AccountAdminProperties.AdminList(pageSize),
                new AccountAdminProperties.Suspension(reasonMaxLength));
    }
}
