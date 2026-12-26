package com.sparta.platform.conventions;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;

import com.sparta.platform.core.error.ErrorCode;
import com.sparta.platform.core.error.SpartaException;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class CursorCodecTest {

    static final byte[] K1 = key('1');
    static final byte[] K2 = key('2');
    static final byte[] K3 = key('3');

    static final String SEARCH_A = CursorCodec.filterHash("a");
    static final String SEARCH_B = CursorCodec.filterHash("b");
    static final List<String> SORT = List.of("2026-12-20T10:00:00Z");
    static final String LAST_ID = "0193ab00-0000-7000-8000-000000000001";

    static byte[] key(char c) {
        byte[] bytes = new byte[CursorCodec.MIN_KEY_BYTES];
        Arrays.fill(bytes, (byte) c);
        return bytes;
    }

    static void assertInvalid(Runnable decode) {
        assertThatThrownBy(decode::run)
                .isInstanceOfSatisfying(SpartaException.class, e -> {
                    assertThat(e.code()).isEqualTo(ErrorCode.INVALID_CURSOR);
                    assertThat(e.field()).isEqualTo("after");
                });
    }

    @Nested
    class SignAndVerify {

        CursorCodec codec = new CursorCodec(K1, null);

        @Test
        void aCursorGivesBackItsPosition() {
            String cursor = codec.encode(SORT, LAST_ID, SEARCH_A);

            CursorCodec.Position position = codec.decode(cursor, SEARCH_A);

            assertThat(position.sortValues()).isEqualTo(SORT);
            assertThat(position.lastId()).isEqualTo(LAST_ID);
        }

        @Test
        void theCursorIsUrlSafeTextWithNoPadding() {
            String cursor = codec.encode(List.of("x?y/z+", "ü"), LAST_ID, SEARCH_A);

            assertThat(cursor).matches("[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+");
        }

        @Test
        void severalSortValuesAndANullValueComeBackInOrder() {
            List<String> sort = Arrays.asList("3", null, "2026-12-20T10:00:00Z");

            CursorCodec.Position position = codec.decode(codec.encode(sort, LAST_ID, SEARCH_A), SEARCH_A);

            assertThat(position.sortValues()).containsExactly("3", null, "2026-12-20T10:00:00Z");
        }

        @Test
        void theReturnedSortValuesCannotBeChanged() {
            CursorCodec.Position position = codec.decode(codec.encode(SORT, LAST_ID, SEARCH_A), SEARCH_A);

            assertThatThrownBy(() -> position.sortValues().add("x")).isInstanceOf(UnsupportedOperationException.class);
        }

        @Test
        void aCursorUsedWithAnotherFilterIsInvalid() {   // AC-7
            String cursor = codec.encode(SORT, LAST_ID, SEARCH_A);

            assertInvalid(() -> codec.decode(cursor, SEARCH_B));
        }

        @Test
        void aChangedBodyIsInvalid() {
            String cursor = codec.encode(SORT, LAST_ID, SEARCH_A);
            String body = cursor.substring(0, cursor.indexOf('.'));
            String forged = Base64.getUrlEncoder().withoutPadding().encodeToString(
                    new String(Base64.getUrlDecoder().decode(body), StandardCharsets.UTF_8)
                            .replace("2026-12-20", "2030-01-01").getBytes(StandardCharsets.UTF_8));

            assertInvalid(() -> codec.decode(forged + cursor.substring(cursor.indexOf('.')), SEARCH_A));
        }

        @Test
        void aChangedSignatureIsInvalid() {
            String cursor = codec.encode(SORT, LAST_ID, SEARCH_A);
            char last = cursor.charAt(cursor.length() - 2);
            String changed = cursor.substring(0, cursor.length() - 2) + (last == 'A' ? 'B' : 'A')
                    + cursor.charAt(cursor.length() - 1);

            assertInvalid(() -> codec.decode(changed, SEARCH_A));
        }

        @Test
        void aCursorSignedWithAnUnknownKeyIsInvalid() {
            String cursor = new CursorCodec(K2, null).encode(SORT, LAST_ID, SEARCH_A);

            assertInvalid(() -> codec.decode(cursor, SEARCH_A));
        }

        @ParameterizedTest
        @ValueSource(strings = {"", ".", "abc", "abc.", ".abc", "a.b.c", "not base64!.abc", "abc.not base64!"})
        void textThatIsNoCursorIsInvalid(String text) {
            assertInvalid(() -> codec.decode(text, SEARCH_A));
        }

        @Test
        void nullIsInvalid() {
            assertInvalid(() -> codec.decode(null, SEARCH_A));
        }

        @Test
        void aVeryLongTextIsInvalid() {
            assertInvalid(() -> codec.decode("a".repeat(CursorCodec.MAX_CURSOR_LENGTH + 1), SEARCH_A));
        }

        @Test
        void aSignedBodyThatIsNotACursorIsInvalid() {
            // Signed with the right key, but the body is not the cursor's JSON: never a 500.
            for (String json : List.of("not json", "[1,2]", "{}", "{\"s\":[],\"f\":\"" + SEARCH_A + "\"}", "null")) {
                String body = Base64.getUrlEncoder().withoutPadding()
                        .encodeToString(json.getBytes(StandardCharsets.UTF_8));
                String cursor = body + "." + signature(body, K1);

                assertInvalid(() -> codec.decode(cursor, SEARCH_A));
            }
        }

        @Test
        void theErrorMessageNeverShowsTheCursor() {
            String cursor = codec.encode(SORT, LAST_ID, SEARCH_A);

            assertThatThrownBy(() -> codec.decode(cursor, SEARCH_B))
                    .hasMessageNotContaining(cursor)
                    .hasMessageNotContaining(LAST_ID);
        }

        String signature(String body, byte[] key) {
            try {
                var mac = javax.crypto.Mac.getInstance("HmacSHA256");
                mac.init(new javax.crypto.spec.SecretKeySpec(key, "HmacSHA256"));
                return Base64.getUrlEncoder().withoutPadding()
                        .encodeToString(mac.doFinal(body.getBytes(StandardCharsets.US_ASCII)));
            } catch (java.security.GeneralSecurityException e) {
                throw new AssertionError(e);
            }
        }
    }

    @Nested
    class Rotation {   // AC-8

        CursorCodec beforeRotation = new CursorCodec(K1, null);
        CursorCodec afterOneRotation = new CursorCodec(K2, K1);
        CursorCodec afterTwoRotations = new CursorCodec(K3, K2);

        @Test
        void aCursorSignedWithThePreviousKeyStillWorks() {
            String cursor = beforeRotation.encode(SORT, LAST_ID, SEARCH_A);

            assertThat(afterOneRotation.decode(cursor, SEARCH_A).lastId()).isEqualTo(LAST_ID);
        }

        @Test
        void aCursorSignedWithAKeyTwoRotationsOldIsInvalid() {
            String cursor = beforeRotation.encode(SORT, LAST_ID, SEARCH_A);

            assertInvalid(() -> afterTwoRotations.decode(cursor, SEARCH_A));
        }

        @Test
        void newCursorsAreSignedWithTheCurrentKey() {
            String cursor = afterOneRotation.encode(SORT, LAST_ID, SEARCH_A);

            assertThat(new CursorCodec(K2, null).decode(cursor, SEARCH_A).lastId()).isEqualTo(LAST_ID);
            assertInvalid(() -> new CursorCodec(K1, null).decode(cursor, SEARCH_A));
        }

        @Test
        void theFilterIsStillCheckedWithThePreviousKey() {
            String cursor = beforeRotation.encode(SORT, LAST_ID, SEARCH_A);

            assertInvalid(() -> afterOneRotation.decode(cursor, SEARCH_B));
        }
    }

    @Nested
    class FilterHash {

        @Test
        void theSameValuesGiveTheSameHash() {
            assertThat(CursorCodec.filterHash("a", "ACTIVE")).isEqualTo(CursorCodec.filterHash("a", "ACTIVE"));
        }

        @Test
        void anyChangeGivesAnotherHash() {
            assertThat(List.of(
                    CursorCodec.filterHash("a", "ACTIVE"),
                    CursorCodec.filterHash("ACTIVE", "a"),
                    CursorCodec.filterHash("aA", "CTIVE"),
                    CursorCodec.filterHash("a"),
                    CursorCodec.filterHash("b", "ACTIVE"),
                    CursorCodec.filterHash((Object) null),
                    CursorCodec.filterHash("null"),
                    CursorCodec.filterHash(""),
                    CursorCodec.filterHash()))
                    .doesNotHaveDuplicates();
        }

        @Test
        void theHashIsUrlSafeText() {
            assertThat(CursorCodec.filterHash("a", 3, true)).matches("[A-Za-z0-9_-]{43}");
        }
    }

    @Nested
    class Keys {

        @Test
        void aShortKeyIsRefused() {
            assertThatThrownBy(() -> new CursorCodec(new byte[CursorCodec.MIN_KEY_BYTES - 1], null))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("current");
            assertThatThrownBy(() -> new CursorCodec(K1, new byte[5]))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("previous");
        }

        @Test
        void keysAreReadAsBase64AndABlankPreviousKeyMeansNone() {
            String b64 = Base64.getEncoder().encodeToString(K1);
            String cursor = new CursorCodec(K1, null).encode(SORT, LAST_ID, SEARCH_A);

            assertThat(CursorCodec.fromBase64(b64, " ").decode(cursor, SEARCH_A).lastId()).isEqualTo(LAST_ID);
            assertThat(CursorCodec.fromBase64(Base64.getEncoder().encodeToString(K2), b64)
                    .decode(cursor, SEARCH_A).lastId()).isEqualTo(LAST_ID);
        }

        @Test
        void aKeyThatIsNotBase64IsRefusedWithoutShowingIt() {
            String secret = "this is not base64 but it is secret!";

            assertThatThrownBy(() -> CursorCodec.fromBase64(secret, null))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageNotContaining(secret);
        }

        @Test
        void aMissingCurrentKeyIsRefused() {
            assertThatThrownBy(() -> CursorCodec.fromBase64(" ", null))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("missing");
        }

        @Test
        void changingTheGivenKeyArrayLaterChangesNothing() {
            byte[] bytes = key('7');
            CursorCodec codec = new CursorCodec(bytes, null);
            String cursor = codec.encode(SORT, LAST_ID, SEARCH_A);
            Arrays.fill(bytes, (byte) 0);

            assertThat(codec.decode(cursor, SEARCH_A).lastId()).isEqualTo(LAST_ID);
        }
    }
}
