package com.sparta.account.password;

import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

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

    /** $argon2id$v=19$m=19456,t=2,p=1$salt$hash: group 1 is the cost. */
    private static final Pattern HASH_FORMAT = Pattern.compile("\\$argon2id\\$v=\\d+\\$(m=\\d+,t=\\d+,p=\\d+)\\$[^$]+\\$[^$]+");

    private final Argon2PasswordEncoder encoder;
    /** "m=19456,t=2,p=1": the cost part a hash made now has. */
    private final String cost;
    /** A hash of a random password with the current cost: what an unknown email is checked against (FR-LI-02). */
    private final String dummy;

    public PasswordHasher(AccountSignupProperties settings) {
        AccountSignupProperties.Argon2 cost = settings.password().argon2();
        this.encoder = new Argon2PasswordEncoder(SALT_BYTES, HASH_BYTES, cost.parallelism(), cost.memoryKib(),
                cost.iterations());
        this.cost = "m=" + cost.memoryKib() + ",t=" + cost.iterations() + ",p=" + cost.parallelism();
        this.dummy = encoder.encode(UUID.randomUUID().toString());
    }

    /** The hash to store in users.password_hash. */
    public String hash(CharSequence password) {
        return encoder.encode(password);
    }

    /** Whether a password is the one a stored hash was made from (login, ACC-06). False for a null or bad hash. */
    public boolean matches(CharSequence password, String hash) {
        return hash != null && encoder.matches(password, hash);
    }

    /**
     * The same Argon2id work as {@link #matches} against a hash no password has, for an account that doesn't exist
     * or has no password (FR-LI-02): a login takes the same time whether the email is known or not. Always false.
     */
    public boolean dummyCheck(CharSequence password) {
        encoder.matches(password, dummy);
        return false;
    }

    /**
     * Whether a stored hash was made with another cost than the settings' (memory, iterations, lanes): after a
     * successful login it is made again with the current cost (ACC-06, gradual upgrade). A hash that isn't Argon2id
     * is left alone (false): matches already refused it.
     */
    public boolean needsRehash(String hash) {
        Matcher parts = HASH_FORMAT.matcher(hash == null ? "" : hash);
        return parts.matches() && !parts.group(1).equals(cost);
    }
}
