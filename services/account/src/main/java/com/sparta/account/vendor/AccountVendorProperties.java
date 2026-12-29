package com.sparta.account.vendor;

import java.net.URI;
import java.net.URISyntaxException;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * The vendor settings of contracts/config/config-catalogue.yaml (account.vendor-name.*, account.vendor-invite.*,
 * ACC-15). No value is written here: defaults come from the catalogue, environment variables override them. A missing
 * or wrong value stops start-up with a message naming the setting.
 *
 * @param vendorName   the channel name's length (FR-VM-03): 1 ≤ min ≤ max ≤ {@value #NAME_COLUMN}, the column's size
 * @param vendorInvite the set-password link: how long it works, and the web page it opens
 */
@ConfigurationProperties("sparta.account")
public record AccountVendorProperties(VendorName vendorName, VendorInvite vendorInvite) {

    /** users.vendor_name is varchar(50) (V1). */
    static final int NAME_COLUMN = 50;

    public AccountVendorProperties {
        Integer min = vendorName == null ? null : vendorName.minLength();
        Integer max = vendorName == null ? null : vendorName.maxLength();
        if (min == null || min < 1 || min > NAME_COLUMN) {
            throw new IllegalArgumentException("setting sparta.account.vendor-name.min-length must be 1 to "
                    + NAME_COLUMN + ", not " + min);
        }
        if (max == null || max < min || max > NAME_COLUMN) {
            throw new IllegalArgumentException("setting sparta.account.vendor-name.max-length must be "
                    + "sparta.account.vendor-name.min-length (" + min + ") to " + NAME_COLUMN + ", not " + max);
        }
        Integer hours = vendorInvite == null ? null : vendorInvite.ttlHours();
        if (hours == null || hours <= 0) {
            throw new IllegalArgumentException("setting sparta.account.vendor-invite.ttl-hours must be a positive "
                    + "number, not " + hours);
        }
        checkLinkUrl(vendorInvite.linkUrl());
    }

    /** vendor-name.*: 2 to 50 characters by default. */
    public record VendorName(Integer minLength, Integer maxLength) {
    }

    /**
     * vendor-invite.*: a link works ttl-hours, once (FR-VM-03); link-url is the web page that sets the password, and
     * the token goes in its fragment ({@code <link-url>#token=...}), which a browser never sends to a server (§8.5).
     */
    public record VendorInvite(Integer ttlHours, String linkUrl) {
    }

    /** The emailed link: an absolute http(s) address of its own, without a fragment (the token's place). */
    private static void checkLinkUrl(String linkUrl) {
        String problem = null;
        if (linkUrl == null || linkUrl.isBlank()) {
            problem = "is missing";
        } else {
            try {
                URI uri = new URI(linkUrl);
                if (!"https".equals(uri.getScheme()) && !"http".equals(uri.getScheme()) || uri.getHost() == null) {
                    problem = "must be an absolute http or https address";
                } else if (uri.getRawFragment() != null) {
                    problem = "must have no # part: the token goes there";
                }
            } catch (URISyntaxException e) {
                problem = "is no address";
            }
        }
        if (problem != null) {
            throw new IllegalArgumentException("setting sparta.account.vendor-invite.link-url " + problem);
        }
    }
}
