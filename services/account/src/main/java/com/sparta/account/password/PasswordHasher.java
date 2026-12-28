package com.sparta.account.password;

import org.springframework.security.crypto.argon2.Argon2PasswordEncoder;
import org.springframework.stereotype.Component;

import com.sparta.account.signup.AccountSignupProperties;

/**
 * Argon2id password hashes (NFR-SE-01): "$argon2id$v=19$m=19456,t=2,p=1$&lt;salt&gt;$&lt;hash&gt;", the standard form,
 * which names its own cost. A random 16-byte salt per hash, so one password gives a different hash each time; a
 * 32-byte hash. The cost comes from the settings; a hash made with an older cost still matches.
 *
 * <p>The plain password is never kept: not in a field, a log or an exception. (Java can't wipe a String; the
 * caller lets it go right after.)
 */
@Component
public class PasswordHasher {

    static final int SALT_BYTES = 16;
    static final int HASH_BYTES = 32;

    private final Argon2PasswordEncoder encoder;

    public PasswordHasher(AccountSignupProperties settings) {
        AccountSignupProperties.Argon2 cost = settings.password().argon2();
        this.encoder = new Argon2PasswordEncoder(SALT_BYTES, HASH_BYTES, cost.parallelism(), cost.memoryKib(),
                cost.iterations());
    }

    /** The hash to store in users.password_hash. */
    public String hash(CharSequence password) {
        return encoder.encode(password);
    }

    /** Whether a password is the one a stored hash was made from (login, ACC-06). False for a null or bad hash. */
    public boolean matches(CharSequence password, String hash) {
        return hash != null && encoder.matches(password, hash);
    }
}
