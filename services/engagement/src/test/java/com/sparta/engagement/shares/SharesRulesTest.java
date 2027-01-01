package com.sparta.engagement.shares;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import com.sparta.platform.core.error.SpartaException;

/** The friend list's rules and the setting (ENG-12 AC-4, D245 a). */
class SharesRulesTest {

    static final UUID ME = UUID.randomUUID();
    static final UUID BEN = UUID.randomUUID();

    @Test
    void oneToMaxDistinctUuidsNotMe() {
        assertThat(Shares.friendIds(ME, List.of(" " + BEN + " "), 2)).containsExactly(BEN);
        for (List<String> wrong : List.of(List.<String>of(), List.of(BEN.toString(), UUID.randomUUID().toString(),
                UUID.randomUUID().toString()), List.of(ME.toString()), List.of(BEN.toString(), BEN.toString()),
                List.of("nope"))) {
            assertThatThrownBy(() -> Shares.friendIds(ME, wrong, 2)).isInstanceOf(SpartaException.class)
                    .hasMessageContaining("friendIds");
        }
    }

    @Test
    void theMaxIsAtLeastOne() {
        assertThat(new ShareSettings(20).maxFriends()).isEqualTo(20);
        assertThatThrownBy(() -> new ShareSettings(0)).hasMessageContaining("max-friends");
        assertThatThrownBy(() -> new ShareSettings(null)).hasMessageContaining("max-friends");
    }
}
