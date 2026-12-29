package com.sparta.account.reset;

import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import com.sparta.account.reset.ResetStore.ResendAnswer;
import com.sparta.account.signup.AccountSignupProperties;
import com.sparta.account.signup.CodeEmail;
import com.sparta.account.signup.SendResult;
import com.sparta.account.signup.SignupCodes;
import com.sparta.account.signup.SignupRules;
import com.sparta.account.user.User;
import com.sparta.account.user.UserRepository;
import com.sparta.account.user.UserStatus;
import com.sparta.platform.core.error.ErrorCode;
import com.sparta.platform.core.error.SpartaException;
import com.sparta.platform.core.id.Ids;

import io.micrometer.core.instrument.MeterRegistry;

/**
 * Password reset, the request (ACC-08, FR-FP-01 to FR-FP-04, FR-FP-09, FR-FP-10): the same answer in the same time for
 * every email, so nobody learns from it which emails have an account (FR-FP-02).
 *
 * <ul>
 *   <li>Start: only the email's format is checked before the reply. The lookup, start_reset and the email run after
 *       it, on a virtual thread with the request's log context (decision D35 a). An ACTIVE account of any role gets a
 *       code; any other email a decoy reset, with no email (FR-FP-10). A hit limit just sends no new code.</li>
 *   <li>Resend: resend_reset runs before the reply, because its 404 and 429 are the answer; the email goes after it,
 *       so a real and a decoy resend take the same time (decision D37 a).</li>
 *   <li>An email that fails after the reply gives the send back (undo_reset) and logs WARN; the person resends.</li>
 * </ul>
 * Never logged: the email, the code, or whether a reset is a decoy (only the metric's kind says it, in sums).
 */
@Service
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
public class ResetService {

    /** account_reset_started_total{kind=real|decoy}: resets stored by a start. */
    static final String METRIC = "account.reset.started";

    private static final Logger log = LoggerFactory.getLogger(ResetService.class);

    private final UserRepository users;
    private final ResetStore store;
    private final SignupCodes codes;
    private final CodeEmail email;
    private final AccountSignupProperties.Code code;
    private final MeterRegistry meters;

    public ResetService(UserRepository users, ResetStore store, SignupCodes codes, CodeEmail email,
            AccountSignupProperties settings, MeterRegistry meters) {
        this.users = users;
        this.store = store;
        this.codes = codes;
        this.email = email;
        this.code = settings.code();
        this.meters = meters;
    }

    // ── start ────────────────────────────────────────────────────────────────

    /** Checks the email's format, hands the rest to a virtual thread and answers at once. */
    public ResetStarted start(String address) {
        if (!SignupRules.validEmail(address)) {
            throw new SpartaException(ErrorCode.FIELD_INVALID, "email");
        }
        UUID resetId = Ids.newId();
        later("reset-start", resetId, () -> startNow(resetId, address));
        return started(resetId);
    }

    /** After the reply: the lookup, the reset (real or decoy) and the email of a real one. */
    void startNow(UUID resetId, String address) {
        String e = address.toLowerCase(Locale.ROOT);
        Optional<User> active = users.findByEmail(e).filter(u -> u.getStatus() == UserStatus.ACTIVE);
        String newCode = active.isPresent() ? codes.newCode() : null;
        SendResult result = store.start(resetId, e, active.map(User::getId).orElse(null),
                newCode == null ? null : SignupCodes.hash(resetId, newCode));
        if (!(result instanceof SendResult.Sent)) {   // the cooldown or the hour's limit: no new code (FR-FP-02)
            log.atInfo().addKeyValue("event", "reset.not_started").addKeyValue("resetId", resetId)
                    .addKeyValue("reason", result instanceof SendResult.TooSoon ? "cooldown" : "limit")
                    .log("reset.not_started");
            return;
        }
        meters.counter(METRIC, "kind", active.isPresent() ? "real" : "decoy").increment();
        log.atInfo().addKeyValue("event", "reset.started").addKeyValue("resetId", resetId).log("reset.started");
        if (active.isPresent()) {
            sendCode(resetId, active.get().getEmail(), e, newCode);
        }
    }

    // ── resend ───────────────────────────────────────────────────────────────

    /** A resetId that is not a UUID names no reset: 404, as the contract has no 400 here (as ACC-05's D3 a). */
    public ResetStarted resend(String resetId) {
        UUID id;
        try {
            id = UUID.fromString(resetId);
        } catch (IllegalArgumentException e) {
            throw new SpartaException(ErrorCode.RESET_NOT_FOUND);
        }
        String newCode = codes.newCode();   // made for a decoy too: the same work either way
        return switch (store.resend(id, SignupCodes.hash(id, newCode))) {
            case ResendAnswer.Sent sent -> {
                // A decoy takes the same path and sends nothing there: the same work before the reply.
                later("reset-resend", id, () -> {
                    if (!sent.decoy()) {
                        resendNow(id, sent.userId(), newCode);
                    }
                });
                yield started(id);
            }
            case ResendAnswer.NotFound gone -> throw new SpartaException(ErrorCode.RESET_NOT_FOUND);
            case ResendAnswer.TooSoon tooSoon -> throw new SpartaException(ErrorCode.RESEND_TOO_SOON, null,
                    Map.of("retryAfterSec", tooSoon.retryAfterSec()));
            case ResendAnswer.Limit limit -> throw new SpartaException(ErrorCode.CODE_LIMIT, null,
                    Map.of("retryAfterSec", limit.retryAfterSec()));
        };
    }

    /** After the reply: the account's address, then the email. */
    void resendNow(UUID resetId, UUID userId, String newCode) {
        String e = store.emailOf(resetId);
        Optional<User> user = users.findById(userId);
        if (e == null || user.isEmpty()) {   // the reset ran out, or the account went, meanwhile
            return;
        }
        sendCode(resetId, user.get().getEmail(), e, newCode);
    }

    // ── shared ───────────────────────────────────────────────────────────────

    private void sendCode(UUID resetId, String to, String lowerEmail, String newCode) {
        Optional<String> failure = email.send(CodeEmail.Kind.RESET, to, newCode);
        if (failure.isPresent()) {
            store.undo(resetId, lowerEmail);
            log.atWarn().addKeyValue("event", "reset.email_failed").addKeyValue("resetId", resetId)
                    .addKeyValue("sesError", failure.get()).log("reset.email_failed");
        }
    }

    private ResetStarted started(UUID resetId) {
        return new ResetStarted(resetId, code.ttlSec(), code.resendCooldownSec());
    }

    /**
     * Runs the work on a virtual thread with the request's log context (its requestId). A failure there reaches no
     * one: it is logged as ERROR with its class only (a message may quote an address), and the person can try again.
     */
    private static void later(String name, UUID resetId, Runnable work) {
        Map<String, String> context = MDC.getCopyOfContextMap();
        Thread.ofVirtual().name(name).start(() -> {
            if (context != null) {
                MDC.setContextMap(context);
            }
            try {
                work.run();
            } catch (RuntimeException e) {
                log.atError().addKeyValue("event", "reset.failed").addKeyValue("resetId", resetId)
                        .addKeyValue("error", e.getClass().getSimpleName()).log("reset.failed");
            } finally {
                MDC.clear();
            }
        });
    }
}
