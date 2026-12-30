package com.sparta.video.vendor;

import com.sparta.platform.copy.CopyTable;

/**
 * vendor_copy (VID-01, §8.8): Video's copy of each vendor, written only by {@link VendorCopyListener} (Account's
 * events) and {@link VendorSync} (the resync). One field group per thing an event carries (decision D116 a): a group
 * is always written whole, and account.renamed has no status, account.suspended no name,
 * account.content_rights_accepted only the vendor. The subscribers group is Engagement's (VID-19).
 *
 * <p>Every group's version is Account's plus 1 ({@link #version}). Readers never wait for it: a vendor not copied yet, or a NULL column, shows a placeholder and fills within a
 * minute (PLT-06). Status: INVITED, ACTIVE, SUSPENDED as Account has them; a removed vendor is DELETED (the row stays,
 * so old content still shows the name; FR-HF-06 filters DELETED out of channel and search queries).
 */
public final class VendorCopy {

    public static final String TABLE = "vendor_copy";
    public static final String NAME = "name";
    public static final String STATUS = "status";
    public static final String RIGHTS = "rights";

    public static final CopyTable VENDOR_COPY = CopyTable.builder(TABLE).key("vendor_id")
            .group(NAME, "name_version", "channel_name")
            .group(STATUS, "status_version", "status")
            .group(RIGHTS, "rights_version", "rights_accepted")
            .group("subscribers", "subs_version", "subscribers")
            .statusColumn("status")
            .build();

    /**
     * The version a group is written with: Account's row version plus 1, for the events and the resync alike. Account
     * starts a row at version 0 (account.created carries 0), but a copy's versions start at 1 (PLT-06: the version
     * columns default to 0, and only a newer version writes). Adding the same 1 everywhere keeps every order.
     */
    public static long version(long accountVersion) {
        return accountVersion + 1;
    }

    private VendorCopy() {
    }
}
