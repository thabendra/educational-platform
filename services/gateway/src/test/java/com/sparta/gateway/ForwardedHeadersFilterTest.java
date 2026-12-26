package com.sparta.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;

/** Client IP from X-Forwarded-For with trusted hops, and identity-header removal (GW-01 unit tests). */
class ForwardedHeadersFilterTest {

    static final String CONNECTION = "10.0.0.7";

    @Test
    void oneTrustedHopTakesTheAddressTheProxyAppended() {
        assertThat(ForwardedHeadersFilter.clientIp(List.of("1.1.1.1, 9.9.9.9"), CONNECTION, 1)).isEqualTo("9.9.9.9");
        assertThat(ForwardedHeadersFilter.clientIp(List.of("9.9.9.9"), CONNECTION, 1)).isEqualTo("9.9.9.9");
    }

    @Test
    void severalHeaderLinesAreOneChain() {
        assertThat(ForwardedHeadersFilter.clientIp(List.of("1.1.1.1", "2.2.2.2, 9.9.9.9"), CONNECTION, 2))
                .isEqualTo("2.2.2.2");
    }

    @Test
    void aShorterChainGivesItsLeftMostEntry() {
        assertThat(ForwardedHeadersFilter.clientIp(List.of("9.9.9.9"), CONNECTION, 3)).isEqualTo("9.9.9.9");
    }

    @Test
    void noHeaderOrNoTrustedHopUsesTheConnection() {
        assertThat(ForwardedHeadersFilter.clientIp(List.of(), CONNECTION, 1)).isEqualTo(CONNECTION);
        assertThat(ForwardedHeadersFilter.clientIp(List.of(" , "), CONNECTION, 1)).isEqualTo(CONNECTION);
        assertThat(ForwardedHeadersFilter.clientIp(List.of("1.1.1.1"), CONNECTION, 0)).isEqualTo(CONNECTION);
    }

    @Test
    void anEntryThatIsNoIpAddressIsIgnored() {   // never a DNS lookup
        assertThat(ForwardedHeadersFilter.clientIp(List.of("evil.example"), CONNECTION, 1)).isEqualTo(CONNECTION);
        assertThat(ForwardedHeadersFilter.clientIp(List.of("1.1.1.1, <script>"), CONNECTION, 1)).isEqualTo(CONNECTION);
    }

    @Test
    void ipv6AddressesAreAddresses() {
        assertThat(ForwardedHeadersFilter.clientIp(List.of("2001:db8::1"), CONNECTION, 1)).isEqualTo("2001:db8::1");
    }

    @Test
    void identityHeadersAndTheWebKeyAreRemovedAndTheForwardedForIsOneAddress() {   // AC-6
        HttpHeaders headers = new HttpHeaders();
        headers.set("X-User-Id", "admin");
        headers.set("X-Role", "ADMIN");
        headers.set("X-Token-Exp", "9999999999");
        headers.set("X-Sparta-Web-Key", "guess");
        headers.set("X-Forwarded-For", "1.1.1.1, 9.9.9.9");
        headers.set("Forwarded", "for=1.1.1.1");
        headers.set("Content-Type", "application/json");

        ForwardedHeadersFilter.clean(headers, "9.9.9.9");

        assertThat(headers.headerNames()).containsExactlyInAnyOrder("Content-Type", "X-Forwarded-For");
        assertThat(headers.get("X-Forwarded-For")).containsExactly("9.9.9.9");
    }
}
