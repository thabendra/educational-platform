package com.sparta.platform.grpc.client;

import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

/**
 * The channel to each target service (CON-02), made when a client of it is first asked for and kept for the
 * service's life: one HTTP/2 connection, which Linkerd balances per request across the target's pods (no client
 * load balancing) and secures with mTLS (so plaintext here). gRPC's own retry is off: the attempts are the policy's.
 *
 * <p>The address is {@code <target>.sparta.svc.cluster.local:<grpc port>}, the target's Kubernetes Service, unless
 * {@code addressOf} gives one (a local run or a test: {@code sparta.grpc.targets.engagement=localhost:9095}).
 */
public final class ClusterChannels implements Function<String, ManagedChannel>, AutoCloseable {

    private final Function<String, String> addressOf;
    private final int grpcPort;
    private final Map<String, ManagedChannel> channels = new ConcurrentHashMap<>();

    /**
     * @param addressOf the address set for a target, or null for its Kubernetes Service
     * @param grpcPort  the gRPC port every SPARTA service listens on (shared.service.grpc-port)
     */
    public ClusterChannels(Function<String, String> addressOf, int grpcPort) {
        this.addressOf = addressOf;
        this.grpcPort = grpcPort;
    }

    /**
     * The channel to a target. A new one starts connecting at once: clients are made at start-up, and a first
     * connection (the transport's classes, DNS, the TCP and HTTP/2 handshakes) can take longer than a 1 s deadline.
     */
    @Override
    public ManagedChannel apply(String target) {
        return channels.computeIfAbsent(target, name -> {
            ManagedChannel channel = ManagedChannelBuilder.forTarget(address(name))
                    .usePlaintext()
                    .disableRetry()
                    .build();
            channel.getState(true);   // connect now, not at the first call
            return channel;
        });
    }

    /** Where a target is reached. */
    String address(String target) {
        String address = addressOf.apply(target);
        if (address != null && !address.isBlank()) {
            return address;
        }
        return target + ".sparta.svc.cluster.local:" + grpcPort;
    }

    /** Closes every channel: calls still running end as CANCELLED. */
    @Override
    public void close() {
        channels.values().forEach(ManagedChannel::shutdown);
        for (ManagedChannel channel : channels.values()) {
            try {
                if (!channel.awaitTermination(5, TimeUnit.SECONDS)) {
                    channel.shutdownNow();
                }
            } catch (InterruptedException e) {
                channel.shutdownNow();
                Thread.currentThread().interrupt();
            }
        }
        channels.clear();
    }
}
