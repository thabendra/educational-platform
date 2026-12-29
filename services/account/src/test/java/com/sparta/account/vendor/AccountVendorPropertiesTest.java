package com.sparta.account.vendor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

/**
 * account.vendor-name.*: 1 ≤ min ≤ max ≤ 50 (the column's size); account.vendor-invite.ttl-hours: positive;
 * vendor-invite.link-url: an absolute http(s) address without a # part. Else start-up stops naming the setting.
 */
class AccountVendorPropertiesTest {

    static final String LINK = "https://app.sparta.example/invite";

    @Test
    void theCataloguesDefaultsAndTheEdgesAreKept() {
        assertThat(settings(2, 50, 48, LINK).vendorName().maxLength()).isEqualTo(50);
        assertThat(settings(1, 1, 1, "http://localhost:3000/invite").vendorInvite().linkUrl())
                .isEqualTo("http://localhost:3000/invite");
    }

    @Test
    void aWrongNameLengthIsNamed() {
        for (Integer min : new Integer[] {null, 0, 51}) {
            assertThatThrownBy(() -> settings(min, 50, 48, LINK))
                    .hasMessageContaining("sparta.account.vendor-name.min-length");
        }
        for (Integer max : new Integer[] {null, 1, 51}) {   // below the minimum 2, or above the column
            assertThatThrownBy(() -> settings(2, max, 48, LINK))
                    .hasMessageContaining("sparta.account.vendor-name.max-length");
        }
        assertThatThrownBy(() -> new AccountVendorProperties(null, invite(48, LINK)))
                .hasMessageContaining("sparta.account.vendor-name.min-length");
    }

    @Test
    void aWrongLifetimeIsNamed() {
        for (Integer hours : new Integer[] {null, 0, -1}) {
            assertThatThrownBy(() -> settings(2, 50, hours, LINK))
                    .hasMessageContaining("sparta.account.vendor-invite.ttl-hours");
        }
        assertThatThrownBy(() -> new AccountVendorProperties(new AccountVendorProperties.VendorName(2, 50), null))
                .hasMessageContaining("sparta.account.vendor-invite.ttl-hours");
    }

    @Test
    void aLinkThatIsNoAbsoluteWebAddressOrHasAFragmentIsNamed() {
        for (String link : new String[] {null, " ", "/invite", "ftp://app.sparta.example/invite",
                "https://app.sparta.example/invite#token=", "https://exa mple/invite"}) {
            assertThatThrownBy(() -> settings(2, 50, 48, link))
                    .hasMessageContaining("sparta.account.vendor-invite.link-url");
        }
    }

    static AccountVendorProperties settings(Integer min, Integer max, Integer hours, String link) {
        return new AccountVendorProperties(new AccountVendorProperties.VendorName(min, max), invite(hours, link));
    }

    private static AccountVendorProperties.VendorInvite invite(Integer hours, String link) {
        return new AccountVendorProperties.VendorInvite(hours, link);
    }
}
