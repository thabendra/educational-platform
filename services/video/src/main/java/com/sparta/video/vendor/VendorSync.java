package com.sparta.video.vendor;

import static com.sparta.video.vendor.VendorCopy.NAME;
import static com.sparta.video.vendor.VendorCopy.RIGHTS;
import static com.sparta.video.vendor.VendorCopy.STATUS;
import static com.sparta.video.vendor.VendorCopy.VENDOR_COPY;
import static com.sparta.video.vendor.VendorCopy.version;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.sparta.contracts.account.v1.AccountStatus;
import com.sparta.contracts.account.v1.AccountSyncItem;
import com.sparta.contracts.account.v1.AccountSyncPage;
import com.sparta.contracts.account.v1.AccountSyncServiceGrpc;
import com.sparta.contracts.common.v1.Role;
import com.sparta.contracts.common.v1.SyncPageRequest;
import com.sparta.platform.copy.Copies;
import com.sparta.platform.copy.ResyncJob;
import com.sparta.platform.copy.ResyncJobs;
import com.sparta.platform.copy.SyncPage;
import com.sparta.platform.grpc.client.GrpcClients;

/**
 * The resync of {@link VendorCopy} from Account's AccountSyncService/ListAccountsForSync (VID-01, PLT-06): at start-up
 * when the copy is empty, weekly, and on demand (POST /actuator/resync/vendor_copy on the management port). The call
 * has caller video's policy (client-policies.yaml: 5 s, 3 tries, RETRY_LATER: the run stops, the next one starts
 * again). Vendors only; each one is three rows, one per group, with the item's version plus 1, the same as its events,
 * so a resync never overwrites a newer event. A REMOVED vendor is DELETED; the resync never deletes a row.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
class VendorSync {

    @Bean
    ResyncJob vendorCopyResync(ResyncJobs resyncs, GrpcClients clients) {
        AccountSyncServiceGrpc.AccountSyncServiceBlockingStub account =
                clients.get(AccountSyncServiceGrpc.AccountSyncServiceBlockingStub.class);
        return resyncs.create(VENDOR_COPY, (afterId, pageSize) -> page(account.listAccountsForSync(
                SyncPageRequest.newBuilder().setAfterId(afterId).setPageSize(pageSize).build())));
    }

    /** One owner page as copy rows: three per vendor, none for a customer or the Super Admin. */
    static SyncPage page(AccountSyncPage page) {
        List<SyncPage.Row> rows = new ArrayList<>();
        for (AccountSyncItem item : page.getItemsList()) {
            if (item.getRole() != Role.VENDOR) {
                continue;
            }
            UUID id = UUID.fromString(item.getUserId());
            long version = version(item.getVersion());
            Map<String, Object> name = new HashMap<>();
            name.put("channel_name", item.hasVendorName() ? item.getVendorName() : null);
            rows.add(new SyncPage.Row(NAME, id, name, version));
            rows.add(new SyncPage.Row(STATUS, id, Map.of("status", status(item.getStatus())), version));
            rows.add(new SyncPage.Row(RIGHTS, id, Map.of("rights_accepted", item.getContentRightsAccepted()),
                    version));
        }
        return new SyncPage(rows, page.getNextAfterId());
    }

    private static String status(AccountStatus status) {
        return switch (status) {
            case REMOVED -> Copies.DELETED;
            case INVITED, ACTIVE, SUSPENDED -> status.name();
            default -> throw new IllegalStateException("a vendor without a status in Account's sync page: " + status);
        };
    }
}
