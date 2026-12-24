package com.sparta.platform.core.grpc;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.concurrent.atomic.AtomicReference;

import io.grpc.Metadata;
import org.junit.jupiter.api.Test;

/** CallerContext (CON-02): who a call is for, in the gRPC Context, never with badly formed header text. */
class CallerContextTest {

    private static final String ALICE = "0190f5c2-1d2e-7a3b-8c4d-5e6f7a8b9c0d";
    private static final String R1 = "0190f5c2-0000-7000-8000-000000000001";

    @Test
    void outsideACallThereIsNoCaller() {
        assertThat(CallerContext.current()).isEqualTo(CallerContext.NONE);
        assertThat(CallerContext.current().hasUser()).isFalse();
    }

    @Test
    void runAndCallSetTheCallerForTheirWorkOnly() throws Exception {
        AtomicReference<CallerContext> seen = new AtomicReference<>();

        CallerContext.of(ALICE, "VENDOR", R1).run(() -> seen.set(CallerContext.current()));
        String role = CallerContext.of(ALICE, "CUSTOMER", R1).call(() -> CallerContext.current().role());

        assertThat(seen.get()).isEqualTo(new CallerContext(ALICE, "VENDOR", R1));
        assertThat(seen.get().hasUser()).isTrue();
        assertThat(role).isEqualTo("CUSTOMER");
        assertThat(CallerContext.current()).isEqualTo(CallerContext.NONE);
    }

    @Test
    void theHeadersGiveTheCaller() {
        Metadata headers = new Metadata();
        headers.put(CallerContext.USER_ID, ALICE);
        headers.put(CallerContext.USER_ROLE, "VENDOR");
        headers.put(CallerContext.REQUEST_ID, R1);

        assertThat(CallerContext.fromHeaders(headers)).isEqualTo(new CallerContext(ALICE, "VENDOR", R1));
        assertThat(CallerContext.fromHeaders(new Metadata())).isEqualTo(CallerContext.NONE);
    }

    @Test
    void badlyFormedValuesAreDropped() {
        assertThat(CallerContext.of("alice\nINFO fake log line", "VENDOR", R1).userId()).isNull();
        assertThat(CallerContext.of("alice\nINFO fake log line", "VENDOR", R1).role()).isNull();   // no user, no role
        assertThat(CallerContext.of(ALICE, "vendor; drop", R1).role()).isNull();
        assertThat(CallerContext.of(ALICE, "VENDOR", "not-a-uuid").requestId()).isNull();
        assertThat(CallerContext.of(ALICE.toUpperCase(), "VENDOR", R1).userId()).isEqualTo(ALICE.toUpperCase());
    }

    @Test
    void theServersOwnRequestIdReplacesAMissingOne() {
        assertThat(CallerContext.of(ALICE, "VENDOR", null).withRequestId(R1))
                .isEqualTo(new CallerContext(ALICE, "VENDOR", R1));
    }
}
