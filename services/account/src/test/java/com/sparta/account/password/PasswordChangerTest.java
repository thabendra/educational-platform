package com.sparta.account.password;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

import com.sparta.account.jwt.IssuedToken;
import com.sparta.account.jwt.Role;
import com.sparta.account.session.SessionService;
import com.sparta.account.session.Tokens;
import com.sparta.account.user.User;
import com.sparta.account.user.UserRepository;
import com.sparta.platform.core.id.Ids;
import com.sparta.platform.outbox.Outbox;

/**
 * PasswordChanger with its parts mocked (ACC-10, ACC-12, decision D47 a): the transaction's two writes, the time in
 * whole milliseconds, nothing written for an account no longer active, and the sessions after commit.
 */
class PasswordChangerTest {

    static final Instant NOW = Instant.parse("2026-12-29T10:00:00.123456Z");

    final UserRepository users = mock(UserRepository.class);
    final PasswordHasher passwords = mock(PasswordHasher.class);
    final SessionService sessions = mock(SessionService.class);
    final Outbox outbox = mock(Outbox.class);
    final TransactionTemplate transaction = mock(TransactionTemplate.class);
    final User user = mock(User.class);
    final UUID userId = Ids.newId();
    PasswordChanger changer;

    @BeforeEach
    void setUp() {
        StaticListableBeanFactory beans = new StaticListableBeanFactory();
        beans.addBean("clock", Clock.fixed(NOW, ZoneOffset.UTC));
        changer = new PasswordChanger(users, passwords, sessions, outbox, transaction,
                beans.getBeanProvider(Clock.class));
        when(user.getId()).thenReturn(userId);
        when(user.getEmail()).thenReturn("mia@example.test");
        when(user.getRole()).thenReturn(Role.CUSTOMER);
        when(user.getFirstName()).thenReturn("Mia");
        when(passwords.hash("Newpass34")).thenReturn("$argon2id$new");
        doAnswer(call -> call.<TransactionCallback<?>>getArgument(0).doInTransaction(mock(TransactionStatus.class)))
                .when(transaction).execute(any());
    }

    @Test
    void theHashTheTimeAndTheEmailRowAreSavedTogether() {
        Instant changedAt = Instant.parse("2026-12-29T10:00:00.123Z");   // whole milliseconds (D44 a)
        when(users.changePassword(userId, "$argon2id$new", changedAt)).thenReturn(Optional.of(3L));

        assertThat(changer.save(user, "Newpass34")).contains(changedAt);

        ArgumentCaptor<Object> payload = ArgumentCaptor.forClass(Object.class);
        verify(outbox).add(eq(PasswordChanger.EMAIL), eq(PasswordChanger.EMAIL_TYPE), eq(1), eq(userId), eq(3L),
                payload.capture());
        assertThat(payload.getValue()).isEqualTo(new PasswordChanger.PasswordChangedEmail("mia@example.test",
                new PasswordChanger.TemplateData("Mia")));
    }

    @Test
    void anAccountNoLongerActiveGetsNothingWritten() {
        when(users.changePassword(any(), anyString(), any())).thenReturn(Optional.empty());

        assertThat(changer.save(user, "Newpass34")).isEmpty();

        verify(outbox, never()).add(anyString(), anyString(), eq(1), any(), anyLong(), any());
    }

    @Test
    void theNewSessionComesAfterEverySessionEnded() {
        Tokens tokens = new Tokens(new IssuedToken("access", 60), "refresh", 2_592_000);
        when(sessions.create(userId, Role.CUSTOMER, true)).thenReturn(tokens);

        assertThat(changer.newSession(user, true)).isSameAs(tokens);

        InOrder order = inOrder(sessions);
        order.verify(sessions).endAll(userId);
        order.verify(sessions).create(userId, Role.CUSTOMER, true);
    }

    @Test
    void theEmailGreetsByTheFirstNameTheChannelNameOrNothing() {
        User vendor = mock(User.class);
        when(vendor.getVendorName()).thenReturn("Blue Films");
        assertThat(PasswordChanger.nameOf(user)).isEqualTo("Mia");
        assertThat(PasswordChanger.nameOf(vendor)).isEqualTo("Blue Films");
        assertThat(PasswordChanger.nameOf(mock(User.class))).isEmpty();
    }

    @Test
    void theEmailRowNeverPrintsTheAddress() {
        assertThat(new PasswordChanger.PasswordChangedEmail("mia@example.test", new PasswordChanger.TemplateData("Mia"))
                .toString()).doesNotContain("mia@example.test");
    }
}
