package com.sparta.account.user;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;

/** The notice emails' payload (ACC-10, ACC-12, ACC-14): the address and a greeting name, never printed. */
class NoticeEmailTest {

    @Test
    void theEmailGreetsByTheFirstNameTheChannelNameOrNothing() {
        User customer = mock(User.class);
        when(customer.getEmail()).thenReturn("mia@example.test");
        when(customer.getFirstName()).thenReturn("Mia");
        User vendor = mock(User.class);
        when(vendor.getVendorName()).thenReturn("Blue Films");

        assertThat(NoticeEmail.to(customer)).isEqualTo(new NoticeEmail("mia@example.test",
                new NoticeEmail.TemplateData("Mia")));
        assertThat(NoticeEmail.nameOf(vendor)).isEqualTo("Blue Films");
        assertThat(NoticeEmail.nameOf(mock(User.class))).isEmpty();
    }

    @Test
    void theAddressIsNeverPrinted() {
        assertThat(new NoticeEmail("mia@example.test", new NoticeEmail.TemplateData("Mia")).toString())
                .doesNotContain("mia@example.test");
    }
}
