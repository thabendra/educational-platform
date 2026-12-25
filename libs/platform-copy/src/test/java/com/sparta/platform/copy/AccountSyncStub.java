package com.sparta.platform.copy;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import com.sparta.contracts.account.v1.AccountStatus;
import com.sparta.contracts.account.v1.AccountSyncItem;
import com.sparta.contracts.account.v1.AccountSyncPage;
import com.sparta.contracts.account.v1.AccountSyncServiceGrpc;
import com.sparta.contracts.common.v1.Role;
import com.sparta.contracts.common.v1.SyncPageRequest;

import io.grpc.ManagedChannel;
import io.grpc.Server;
import io.grpc.Status;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import io.grpc.stub.StreamObserver;

/**
 * Account's sync call as an in-process gRPC server built from the real account.proto (A-30), following the spec's
 * paging rules: rows in primary-key order, WHERE id > after_id ORDER BY id LIMIT page_size; next_after_id is the
 * page's last id, or empty when fewer than page_size came back. {@link #source()} is what ENG-01's SyncSource will
 * do: call ListAccountsForSync and map each item to test_copy's name group (name = username, status).
 */
final class AccountSyncStub extends AccountSyncServiceGrpc.AccountSyncServiceImplBase implements AutoCloseable {

    private final List<AccountSyncItem> items = Collections.synchronizedList(new ArrayList<>());
    final List<Integer> pageSizes = Collections.synchronizedList(new ArrayList<>());
    final AtomicInteger calls = new AtomicInteger();
    volatile int failOnCall;
    private final Server server;
    private final ManagedChannel channel;

    AccountSyncStub() {
        String name = InProcessServerBuilder.generateName();
        try {
            server = InProcessServerBuilder.forName(name).directExecutor().addService(this).build().start();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        channel = InProcessChannelBuilder.forName(name).directExecutor().build();
    }

    void users(int count) {
        for (int i = 0; i < count; i++) {
            add(AccountSyncItem.newBuilder().setUserId(UUID.randomUUID().toString()).setRole(Role.CUSTOMER)
                    .setStatus(AccountStatus.ACTIVE).setUsername("user-" + i).setVersion(3).build());
        }
    }

    void add(AccountSyncItem item) {
        items.add(item);
    }

    void remove(UUID id) {
        items.removeIf(i -> i.getUserId().equals(id.toString()));
    }

    /** The ids in the owner's order (UUIDs compared as text, like PostgreSQL compares uuid columns). */
    List<UUID> ids() {
        return sorted().stream().map(i -> UUID.fromString(i.getUserId())).toList();
    }

    private List<AccountSyncItem> sorted() {
        synchronized (items) {
            return items.stream().sorted((a, b) -> a.getUserId().compareTo(b.getUserId())).toList();
        }
    }

    /** The SyncSource of test_copy: a gRPC client of this stub. */
    SyncSource source() {
        var stub = AccountSyncServiceGrpc.newBlockingStub(channel);
        return (afterId, pageSize) -> {
            AccountSyncPage page = stub.listAccountsForSync(
                    SyncPageRequest.newBuilder().setAfterId(afterId).setPageSize(pageSize).build());
            List<SyncPage.Row> rows = page.getItemsList().stream().map(item -> new SyncPage.Row("name",
                    UUID.fromString(item.getUserId()),
                    Map.of("name", item.getUsername(),
                            "status", item.getStatus() == AccountStatus.REMOVED ? Copies.DELETED : item.getStatus().name()),
                    item.getVersion())).toList();
            return new SyncPage(rows, page.getNextAfterId());
        };
    }

    @Override
    public void listAccountsForSync(SyncPageRequest request, StreamObserver<AccountSyncPage> reply) {
        int call = calls.incrementAndGet();
        if (call == failOnCall) {
            reply.onError(Status.UNAVAILABLE.withDescription("account is down").asRuntimeException());
            return;
        }
        pageSizes.add(request.getPageSize());
        List<AccountSyncItem> page = sorted().stream()
                .filter(i -> i.getUserId().compareTo(request.getAfterId()) > 0)
                .limit(request.getPageSize())
                .toList();
        String next = page.size() < request.getPageSize() ? "" : page.get(page.size() - 1).getUserId();
        reply.onNext(AccountSyncPage.newBuilder().addAllItems(page).setNextAfterId(next).build());
        reply.onCompleted();
    }

    @Override
    public void close() {
        channel.shutdownNow();
        server.shutdownNow();
    }
}
