package com.sparta.account.signup;

import java.util.regex.Pattern;

import org.springframework.stereotype.Component;

import com.sparta.platform.core.error.ErrorCode;
import com.sparta.platform.core.error.SpartaException;

/**
 * The field rules of sign-up (FR-SU-01 to FR-SU-04), with the limits from the settings, so a changed setting changes
 * the rule. Fields are checked in the form's order and the first broken one is named: 400 FIELD_INVALID with
 * {@code field}; then the confirmation: 400 PASSWORD_MISMATCH on {@code passwordConfirm}.
 *
 * <p>Lengths count characters (code points), as CON-04's TextLength does, so an emoji is one. Every text arrives
 * trimmed, and empty means null (CON-04).
 */
@Component
public class SignupRules {

    /** The contract's and SES's limit for a whole address. */
    static final int EMAIL_MAX = 254;

    /**
     * An address SES can deliver to: one {@code @}; a local part of the characters RFC 5322 allows without quotes,
     * 1–64 long, no dot at either end or twice in a row; a domain of at least two labels (letters, digits, hyphens,
     * no hyphen at either end) whose last one starts with a letter. No spaces, no quoted or IP-address forms.
     */
    private static final Pattern EMAIL = Pattern.compile(
            "(?=[^@]{1,64}@)[A-Za-z0-9!#$%&'*+/=?^_`{|}~-]+(?:\\.[A-Za-z0-9!#$%&'*+/=?^_`{|}~-]+)*"
                    + "@(?:[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?\\.)+"
                    + "[A-Za-z](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?");

    private static final Pattern LOWER = Pattern.compile("[a-z]");
    private static final Pattern UPPER = Pattern.compile("[A-Z]");
    private static final Pattern DIGIT = Pattern.compile("[0-9]");

    private final int nameMax;
    private final Pattern username;
    private final int passwordMin;
    private final int passwordMax;

    public SignupRules(AccountSignupProperties settings) {
        this.nameMax = settings.name().maxLength();
        this.username = settings.usernamePattern();
        this.passwordMin = settings.password().minLength();
        this.passwordMax = settings.password().maxLength();
    }

    /** Throws a SpartaException for the first broken rule; returns normally when the request is valid. */
    public void check(SignupRequest request) {
        name(request.firstName(), "firstName");
        name(request.lastName(), "lastName");
        require(request.username() != null && username.matcher(request.username()).matches(), "username");
        require(validEmail(request.email()), "email");
        require(strongEnough(request.password()), "password");
        require(request.passwordConfirm() != null, "passwordConfirm");
        if (!request.password().equals(request.passwordConfirm())) {
            throw new SpartaException(ErrorCode.PASSWORD_MISMATCH, "passwordConfirm");
        }
    }

    /**
     * The profile's rules (ACC-11, FR-PF-02): the same name and username rules as sign-up, in the form's order. The
     * texts must already be cleaned by CON-04's rules (empty is null).
     */
    public void checkProfile(String firstName, String lastName, String usernameText) {
        name(firstName, "firstName");
        name(lastName, "lastName");
        require(usernameText != null && username.matcher(usernameText).matches(), "username");
    }

    /**
     * A new password (ACC-10 reset, ACC-12 change, FR-FP-05): the sign-up's rule (FR-SU-04) on {@code newPassword},
     * then 400 PASSWORD_MISMATCH on {@code newPasswordConfirm} when the confirmation differs.
     */
    public void checkNewPassword(String newPassword, String newPasswordConfirm) {
        checkPassword(newPassword, "newPassword", newPasswordConfirm, "newPasswordConfirm");
    }

    /**
     * The first password of an invited account (ACC-15 accept, FR-SU-04): the same rule on {@code password}, then
     * PASSWORD_MISMATCH on {@code passwordConfirm}.
     */
    public void checkPassword(String password, String passwordConfirm) {
        checkPassword(password, "password", passwordConfirm, "passwordConfirm");
    }

    private void checkPassword(String password, String field, String confirm, String confirmField) {
        require(strongEnough(password), field);
        require(confirm != null, confirmField);
        if (!password.equals(confirm)) {
            throw new SpartaException(ErrorCode.PASSWORD_MISMATCH, confirmField);
        }
    }

    /** The email rule alone (FR-SU-03): also what ACC-06's login and ACC-08's reset need. */
    public static boolean validEmail(String email) {
        return email != null && email.length() <= EMAIL_MAX && EMAIL.matcher(email).matches();
    }

    private void name(String value, String field) {
        require(value != null && length(value) <= nameMax, field);
    }

    private boolean strongEnough(String password) {
        if (password == null) {
            return false;
        }
        int length = length(password);
        return length >= passwordMin && length <= passwordMax && LOWER.matcher(password).find()
                && UPPER.matcher(password).find() && DIGIT.matcher(password).find();
    }

    private static int length(String text) {
        return text.codePointCount(0, text.length());
    }

    private static void require(boolean ok, String field) {
        if (!ok) {
            throw new SpartaException(ErrorCode.FIELD_INVALID, field);
        }
    }
}
