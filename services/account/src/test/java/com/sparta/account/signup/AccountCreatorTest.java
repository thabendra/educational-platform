package com.sparta.account.signup;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.SQLException;

import org.hibernate.exception.ConstraintViolationException;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;

import com.sparta.platform.core.error.ErrorCode;

/** Which unique index refused a new customer (FR-SU-13); VerifyApiTest covers both on a real PostgreSQL. */
class AccountCreatorTest {

    @Test
    void theEmailIndexIsEmailAlreadyRegistered() {
        assertThat(AccountCreator.clash(violation("users_email_uk"))).contains(ErrorCode.EMAIL_ALREADY_REGISTERED);
    }

    @Test
    void theUsernameIndexIsUsernameTaken() {
        assertThat(AccountCreator.clash(violation("users_username_uk"))).contains(ErrorCode.USERNAME_TAKEN);
    }

    @Test
    void theVendorNameIndexIsVendorNameTaken() {   // ACC-15, CR-12
        assertThat(AccountCreator.clash(violation("users_vendor_name_uk"))).contains(ErrorCode.VENDOR_NAME_TAKEN);
    }

    @Test
    void anyOtherViolationIsNoClash_aProgrammingErrorPassedOn() {
        assertThat(AccountCreator.clash(violation("users_customer_fields_ck"))).isEmpty();
        assertThat(AccountCreator.clash(violation(null))).isEmpty();
        assertThat(AccountCreator.clash(new DataIntegrityViolationException("no cause"))).isEmpty();
    }

    private static DataIntegrityViolationException violation(String constraint) {
        return new DataIntegrityViolationException("insert failed",
                new ConstraintViolationException("duplicate", new SQLException("23505"), constraint));
    }
}
