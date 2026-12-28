package com.sparta.gateway;

import java.net.InetAddress;
import java.net.Inet6Address;

/** The parts the rate limiters share (GW-03): a request's buckets, the decision, and the IP key. */
public final class RateLimits {

    private RateLimits() {
    }

    /**
     * One bucket a request counts in.
     *
     * @param name  the key without the rl: prefix and the minute: ip:{ipKey}, u:{userId} or op:{routeId}:{subject}
     * @param limit requests per minute
     */
    public record Bucket(String name, int limit) {

        public Bucket {
            if (limit <= 0) {
                throw new IllegalArgumentException("bucket " + name + ": a limit must be above 0, not " + limit);
            }
        }
    }

    /**
     * The outcome for one request.
     *
     * @param allowed       false: 429 RATE_LIMITED, and nothing was counted
     * @param limit         the tightest bucket's limit (RateLimit-Limit)
     * @param remaining     how many more that bucket allows (RateLimit-Remaining)
     * @param retryAfterSec when refused: the largest wait of the full buckets (Retry-After); else 0
     * @param bucket        the deciding bucket's place in the request's list: refused, the full one with the
     *                      largest wait (the metric's bucket tag); allowed, the tightest
     */
    public record Decision(boolean allowed, int limit, long remaining, long retryAfterSec, int bucket) {
    }

    /**
     * The client's IP as a bucket key: an IPv4 address as it is, an IPv6 address as its /64 prefix (one network:
     * a host gets a whole /64, so per address would be no limit). Text that is no IP literal stays as it is; nothing
     * is ever looked up in DNS.
     */
    public static String ipKey(String ip) {
        InetAddress address;
        try {
            address = InetAddress.ofLiteral(ip);
        } catch (IllegalArgumentException | NullPointerException e) {
            return String.valueOf(ip);
        }
        if (!(address instanceof Inet6Address)) {
            return address.getHostAddress();
        }
        byte[] b = address.getAddress();
        StringBuilder prefix = new StringBuilder();
        for (int i = 0; i < 8; i += 2) {
            prefix.append(Integer.toHexString(((b[i] & 0xff) << 8) | (b[i + 1] & 0xff))).append(':');
        }
        return prefix.append(":/64").toString();
    }
}
