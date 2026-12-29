package com.sparta.account.admin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

/** account.admin-list.page-size: 1 to 100 (PageArgs' maximum), else start-up stops naming the setting. */
class AccountAdminPropertiesTest {

    @Test
    void aSizeFromOneToOneHundredIsKept() {
        assertThat(new AccountAdminProperties(new AccountAdminProperties.AdminList(20)).adminList().pageSize())
                .isEqualTo(20);
        assertThat(new AccountAdminProperties(new AccountAdminProperties.AdminList(1)).adminList().pageSize())
                .isEqualTo(1);
        assertThat(new AccountAdminProperties(new AccountAdminProperties.AdminList(100)).adminList().pageSize())
                .isEqualTo(100);
    }

    @Test
    void aMissingOrWrongSizeIsNamed() {
        for (Integer size : new Integer[] {null, 0, -1, 101}) {
            assertThatThrownBy(() -> new AccountAdminProperties(new AccountAdminProperties.AdminList(size)))
                    .hasMessageContaining("sparta.account.admin-list.page-size");
        }
        assertThatThrownBy(() -> new AccountAdminProperties(null))
                .hasMessageContaining("sparta.account.admin-list.page-size");
    }
}
