package com.sparta.account.signup;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.sparta.platform.core.error.ErrorCode;
import com.sparta.platform.core.error.SpartaException;

/** FR-SU-01 to FR-SU-04: every field rule with good and bad values, and which field a refusal names. */
class SignupRulesTest {

    private final SignupRules rules = new SignupRules(TestSignupSettings.defaults());

    @Test
    void aValidRequestPasses() {
        assertThatCode(() -> rules.check(valid())).doesNotThrowAnyException();
    }

    // ── names ─────────────────────────────────────────────────────────────────

    @ParameterizedTest
    @NullSource                              // missing, or empty after trimming (CON-04)
    void aMissingFirstNameIsRefused(String name) {
        assertRefused(with(name, "Kim", "mia_k", "mia@example.test", "Secret12", "Secret12"), "firstName");
    }

    @Test
    void namesMayHave50CharactersNot51() {
        String fifty = "a".repeat(50);
        assertThatCode(() -> rules.check(with(fifty, fifty, "mia_k", "mia@example.test", "Secret12", "Secret12")))
                .doesNotThrowAnyException();
        assertRefused(with(fifty + "a", "Kim", "mia_k", "mia@example.test", "Secret12", "Secret12"), "firstName");
        assertRefused(with("Mia", fifty + "a", "mia_k", "mia@example.test", "Secret12", "Secret12"), "lastName");
    }

    @Test
    void aNameCountsCharactersNotUtf16Units() {   // 50 emoji are 100 UTF-16 units, but 50 characters
        String emoji = "😀".repeat(50);
        assertThatCode(() -> rules.check(with(emoji, "Zoë", "mia_k", "mia@example.test", "Secret12", "Secret12")))
                .doesNotThrowAnyException();
    }

    // ── username (FR-SU-02) ───────────────────────────────────────────────────

    @ParameterizedTest
    @ValueSource(strings = {"abc", "John_1", "a_b_c", "ABC123", "abcdefghijklmnopqrstuvwxyz1234"})
    void goodUsernames(String username) {
        assertThatCode(() -> rules.check(with("Mia", "Kim", username, "mia@example.test", "Secret12", "Secret12")))
                .doesNotThrowAnyException();
    }

    @ParameterizedTest
    @ValueSource(strings = {"ab", "abcdefghijklmnopqrstuvwxyz12345", "john-1", "john 1", "jöhn", "john.1", "j@hn"})
    void badUsernames(String username) {
        assertRefused(with("Mia", "Kim", username, "mia@example.test", "Secret12", "Secret12"), "username");
    }

    @Test
    void theUsernameRuleIsTheSetting() {
        SignupRules digitsOnly = new SignupRules(TestSignupSettings.with(8, 128, 50, "^[0-9]{4}$"));
        assertThatCode(() -> digitsOnly.check(with("Mia", "Kim", "1234", "mia@example.test", "Secret12", "Secret12")))
                .doesNotThrowAnyException();
        assertRefused(digitsOnly, with("Mia", "Kim", "mia_k", "mia@example.test", "Secret12", "Secret12"), "username");
    }

    // ── email (FR-SU-03) ──────────────────────────────────────────────────────

    @ParameterizedTest
    @ValueSource(strings = {"mia@example.test", "Mia.Kim@Example.Test", "mia+films@mail.example.test",
            "o'neil@example.test", "a@b.co", "x@xn--p1ai.example", "mia_k-1@sub-domain.example.test"})
    void goodEmails(String email) {
        assertThat(SignupRules.validEmail(email)).as(email).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"mia", "mia@", "@example.test", "mia@localhost", "mia@@example.test", "mia@exa@mple.test",
            "mia @example.test", ".mia@example.test", "mia.@example.test", "mi..a@example.test", "mia@-example.test",
            "mia@example-.test", "mia@example.123", "mia@example..test", "mia@[127.0.0.1]", "\"mia\"@example.test",
            "mía@example.test", "mia@exämple.test"})
    void badEmails(String email) {
        assertThat(SignupRules.validEmail(email)).as(email).isFalse();
        assertRefused(with("Mia", "Kim", "mia_k", email, "Secret12", "Secret12"), "email");
    }

    @Test
    void anEmailHasAt254CharactersAndALocalPartAt64() {
        String local64 = "a".repeat(64);
        String domain = "b".repeat(63) + "." + "c".repeat(63) + "." + "d".repeat(56) + ".test";   // 189
        assertThat(SignupRules.validEmail(local64 + "@" + domain)).isTrue();                     // 254
        assertThat(SignupRules.validEmail(local64 + "a@" + domain)).isFalse();                   // 65 before @
        assertThat(SignupRules.validEmail(local64 + "@b" + domain)).isFalse();                   // 255
        assertThat(SignupRules.validEmail(null)).isFalse();
    }

    // ── password (FR-SU-04) ───────────────────────────────────────────────────

    @Test
    void ac4_abc12345IsRefusedOnPassword() {   // no capital letter
        assertRefused(with("Mia", "Kim", "mia_k", "mia@example.test", "abc12345", "abc12345"), "password");
    }

    @ParameterizedTest
    @CsvSource({"Secret1, too short", "SECRET12, no lower case", "Secretly, no digit", "secret12, no capital",
            "ÉCOLE123, an accented capital is no lower case"})
    void weakPasswords(String password, String why) {
        assertRefused(with("Mia", "Kim", "mia_k", "mia@example.test", password, password), "password");
    }

    @Test
    void anyOtherCharacterMayBeInAPassword() {   // the classes are the contract's ASCII ones; the rest is free
        String password = "Sécret 12 😀!";
        assertThatCode(() -> rules.check(with("Mia", "Kim", "mia_k", "mia@example.test", password, password)))
                .doesNotThrowAnyException();
    }

    @Test
    void aPasswordIs8To128Characters() {
        String at128 = "Aa1" + "x".repeat(125);
        assertThatCode(() -> rules.check(with("Mia", "Kim", "mia_k", "mia@example.test", "Secret12", "Secret12")))
                .doesNotThrowAnyException();
        assertThatCode(() -> rules.check(with("Mia", "Kim", "mia_k", "mia@example.test", at128, at128)))
                .doesNotThrowAnyException();
        assertRefused(with("Mia", "Kim", "mia_k", "mia@example.test", at128 + "x", at128 + "x"), "password");
        assertRefused(with("Mia", "Kim", "mia_k", "mia@example.test", null, "Secret12"), "password");
    }

    @Test
    void thePasswordLengthsAreTheSettings() {
        SignupRules longer = new SignupRules(TestSignupSettings.with(12, 20, 50, "^[A-Za-z0-9_]{3,30}$"));
        assertRefused(longer, with("Mia", "Kim", "mia_k", "mia@example.test", "Secret12345", "Secret12345"),
                "password");
        assertThatCode(() -> longer.check(with("Mia", "Kim", "mia_k", "mia@example.test", "Secret123456",
                "Secret123456"))).doesNotThrowAnyException();
    }

    // ── the confirmation ──────────────────────────────────────────────────────

    @Test
    void aDifferentConfirmationIsPasswordMismatch() {
        SpartaException e = refusal(rules, with("Mia", "Kim", "mia_k", "mia@example.test", "Secret12", "Secret13"));
        assertThat(e.code()).isEqualTo(ErrorCode.PASSWORD_MISMATCH);
        assertThat(e.field()).isEqualTo("passwordConfirm");
    }

    @Test
    void aMissingConfirmationIsFieldInvalid() {
        assertRefused(with("Mia", "Kim", "mia_k", "mia@example.test", "Secret12", null), "passwordConfirm");
    }

    @Test
    void theFirstBrokenFieldInTheFormsOrderIsNamed() {
        assertRefused(with(null, null, "x", "bad", "weak", null), "firstName");
        assertRefused(with("Mia", "Kim", "x", "bad", "weak", null), "username");
        assertRefused(with("Mia", "Kim", "mia_k", "bad", "weak", null), "email");
    }

    // ── a new password (ACC-10, ACC-12) ───────────────────────────────────────

    @Test
    void aNewPasswordFollowsTheSignUpRule() {   // FR-FP-05 → FR-SU-04
        assertThatCode(() -> rules.checkNewPassword("Newpass12", "Newpass12")).doesNotThrowAnyException();
        for (String weak : new String[] {"abc12345", "ABC12345", "Abcdefgh", "Abc1234", "A1" + "a".repeat(127), null}) {
            SpartaException e = catchThrowableOfType(SpartaException.class,
                    () -> rules.checkNewPassword(weak, weak));
            assertThat(e.code()).as(String.valueOf(weak)).isEqualTo(ErrorCode.FIELD_INVALID);
            assertThat(e.field()).isEqualTo("newPassword");
        }
    }

    @Test
    void anInvitesFirstPasswordFollowsTheSameRuleOnItsOwnFields() {   // ACC-15 accept
        assertThatCode(() -> rules.checkPassword("Newpass12", "Newpass12")).doesNotThrowAnyException();
        SpartaException weak = catchThrowableOfType(SpartaException.class, () -> rules.checkPassword("abc12345",
                "abc12345"));
        assertThat(weak.code()).isEqualTo(ErrorCode.FIELD_INVALID);
        assertThat(weak.field()).isEqualTo("password");
        SpartaException missing = catchThrowableOfType(SpartaException.class, () -> rules.checkPassword("Newpass12",
                null));
        assertThat(missing.field()).isEqualTo("passwordConfirm");
        SpartaException mismatch = catchThrowableOfType(SpartaException.class, () -> rules.checkPassword("Newpass12",
                "Newpass13"));
        assertThat(mismatch.code()).isEqualTo(ErrorCode.PASSWORD_MISMATCH);
        assertThat(mismatch.field()).isEqualTo("passwordConfirm");
    }

    @Test
    void aNewPasswordsConfirmationMustMatch() {
        SpartaException mismatch = catchThrowableOfType(SpartaException.class,
                () -> rules.checkNewPassword("Newpass12", "Newpass13"));
        assertThat(mismatch.code()).isEqualTo(ErrorCode.PASSWORD_MISMATCH);
        assertThat(mismatch.field()).isEqualTo("newPasswordConfirm");
        SpartaException missing = catchThrowableOfType(SpartaException.class,
                () -> rules.checkNewPassword("Newpass12", null));
        assertThat(missing.code()).isEqualTo(ErrorCode.FIELD_INVALID);
        assertThat(missing.field()).isEqualTo("newPasswordConfirm");
    }

    @Test
    void theRequestNeverPrintsTheEmailOrPasswords() {
        assertThat(valid().toString()).contains("mia_k").doesNotContain("mia@example.test")
                .doesNotContain("Secret12");
    }

    // ── helpers ───────────────────────────────────────────────────────────────

    private static SignupRequest valid() {
        return with("Mia", "Kim", "mia_k", "mia@example.test", "Secret12", "Secret12");
    }

    private static SignupRequest with(String first, String last, String username, String email, String password,
            String confirm) {
        return new SignupRequest(first, last, username, email, password, confirm);
    }

    private void assertRefused(SignupRequest request, String field) {
        assertRefused(rules, request, field);
    }

    private static void assertRefused(SignupRules rules, SignupRequest request, String field) {
        SpartaException e = refusal(rules, request);
        assertThat(e.code()).isEqualTo(ErrorCode.FIELD_INVALID);
        assertThat(e.field()).isEqualTo(field);
    }

    private static SpartaException refusal(SignupRules rules, SignupRequest request) {
        SpartaException e = catchThrowableOfType(SpartaException.class, () -> rules.check(request));
        assertThat(e).as("refused").isNotNull();
        return e;
    }
}
