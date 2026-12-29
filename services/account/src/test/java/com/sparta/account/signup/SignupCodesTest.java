package com.sparta.account.signup;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

import org.junit.jupiter.api.Test;

/** FR-SU-06: the code's form, its spread, and the hash Redis keeps instead of it. */
class SignupCodesTest {

    private final SignupCodes codes = new SignupCodes(TestSignupSettings.defaults());

    @Test
    void aCodeIsSixDigitsWithLeadingZerosKept() {
        Set<Character> firsts = new HashSet<>();
        for (int i = 0; i < 2000; i++) {
            String code = codes.newCode();
            assertThat(code).matches("[0-9]{6}");
            firsts.add(code.charAt(0));
        }
        assertThat(firsts).contains('0');   // a code may start with 0 (2,000 tries: missing it is 1 in 10^91)
        assertThat(firsts).hasSize(10);
    }

    @Test
    void codesDiffer() {
        Set<String> seen = new HashSet<>();
        for (int i = 0; i < 1000; i++) {
            seen.add(codes.newCode());
        }
        assertThat(seen).hasSizeGreaterThan(990);   // a million values: a few repeats at most
    }

    @Test
    void theLengthIsTheSetting() {
        SignupCodes eight = new SignupCodes(
                TestSignupSettings.withCode(new AccountSignupProperties.Code(8, 600, 60, 5, 5, 5)));
        assertThat(eight.newCode()).matches("[0-9]{8}");
    }

    @Test
    void theHashIsSha256HexOfIdAndCode() {
        UUID id = UUID.fromString("0193f6a2-2c1e-7b3d-9a10-5e8f2c7d4b61");

        String hash = SignupCodes.hash(id, "123456");

        assertThat(hash).matches("[0-9a-f]{64}").doesNotContain("123456");
        assertThat(SignupCodes.hash(id, "123456")).isEqualTo(hash);
        assertThat(SignupCodes.hash(id, "123457")).isNotEqualTo(hash);
        assertThat(SignupCodes.hash(UUID.randomUUID(), "123456")).isNotEqualTo(hash);   // per sign-up
        // printf '0193f6a2-2c1e-7b3d-9a10-5e8f2c7d4b61:123456' | sha256sum
        assertThat(hash).isEqualTo("39daf2f89693d37815b11f17ae68cb041f346e4f319f5c24ee9a347af295ea57");
    }
}
