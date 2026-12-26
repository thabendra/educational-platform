package com.sparta.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.UUID;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.Test;

/** Request ids (NFR-MA-01): a valid UUID is kept, anything else becomes a new UUIDv7. */
class RequestIdFilterTest {

    @Test
    void aValidUuidIsKept() {
        assertThat(RequestIdFilter.acceptOrCreate("0193ab00-0000-7000-8000-000000000001"))
                .isEqualTo("0193ab00-0000-7000-8000-000000000001");
        assertThat(RequestIdFilter.acceptOrCreate("6F9619FF-8B86-D011-B42D-00C04FC964FF"))
                .isEqualTo("6F9619FF-8B86-D011-B42D-00C04FC964FF");
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"junk", "0193ab00-0000-7000-8000-00000000000", "0193ab00-0000-7000-8000-000000000001\nx",
            "{0193ab00-0000-7000-8000-000000000001}"})
    void anythingElseBecomesANewUuidV7(String given) {
        String id = RequestIdFilter.acceptOrCreate(given);

        assertThat(UUID.fromString(id).version()).isEqualTo(7);
    }
}
