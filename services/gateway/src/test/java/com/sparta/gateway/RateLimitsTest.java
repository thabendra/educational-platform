package com.sparta.gateway;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

/** The IP key and the bucket rule (GW-03). */
class RateLimitsTest {

    @Test
    void anIpv4AddressIsItsOwnKey() {
        assertThat(RateLimits.ipKey("203.0.113.7")).isEqualTo("203.0.113.7");
    }

    @Test
    void anIpv6AddressIsKeyedByItsSlash64() {   // one host has a whole /64
        assertThat(RateLimits.ipKey("2001:db8:1:2:aaaa:bbbb:cccc:dddd")).isEqualTo("2001:db8:1:2::/64");
        assertThat(RateLimits.ipKey("2001:db8:1:2::1")).isEqualTo(RateLimits.ipKey("2001:db8:1:2:ffff::9"));
        assertThat(RateLimits.ipKey("2001:db8:1:3::1")).isNotEqualTo(RateLimits.ipKey("2001:db8:1:2::1"));
        assertThat(RateLimits.ipKey("::1")).isEqualTo("0:0:0:0::/64");
    }

    @Test
    void textThatIsNoIpStaysAsItIsAndIsNeverLookedUp() {
        assertThat(RateLimits.ipKey("not-an-ip.example")).isEqualTo("not-an-ip.example");
        assertThat(RateLimits.ipKey(null)).isEqualTo("null");
    }

    @Test
    void aBucketNeedsALimitAboveZero() {
        assertThatThrownBy(() -> new RateLimits.Bucket("ip:x", 0)).hasMessageContaining("above 0");
    }
}
