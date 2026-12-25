package com.sparta.platform.copy;

import static org.assertj.core.api.Assertions.assertThat;

import java.lang.reflect.RecordComponent;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;

import com.google.protobuf.Descriptors.Descriptor;
import com.google.protobuf.Descriptors.FieldDescriptor;
import com.google.protobuf.Descriptors.FileDescriptor;
import com.google.protobuf.Descriptors.MethodDescriptor;
import com.google.protobuf.Descriptors.ServiceDescriptor;
import com.sparta.contracts.account.v1.AccountSyncItem;
import com.sparta.contracts.account.v1.AccountSyncPage;
import com.sparta.contracts.account.v1.Me;
import com.sparta.contracts.events.AccountContentRightsAccepted;
import com.sparta.contracts.events.AccountCreated;
import com.sparta.contracts.events.AccountReactivated;
import com.sparta.contracts.events.AccountRemoved;
import com.sparta.contracts.events.AccountRenamed;
import com.sparta.contracts.events.AccountSuspended;
import com.sparta.contracts.events.Envelope;
import com.sparta.contracts.events.VideoDeleted;
import com.sparta.contracts.events.VideoPublished;
import com.sparta.contracts.events.VideoUpdated;
import com.sparta.contracts.video.v1.VideoSyncItem;
import com.sparta.contracts.video.v1.VideoSyncPage;

/**
 * The sync calls' contract (PLT-06 AC-13 and the contract tests), read from the generated protos' descriptors and
 * the generated event records (made from events.yaml on every build, CON-01):
 * <ul>
 *   <li>no sync reply carries an email, at any depth (NFR-PR-01);</li>
 *   <li>every copied column of the spec's copy tables comes from a field of the owner's events and from a field of its
 *       sync item, so the resync can fill exactly what the events fill.</li>
 * </ul>
 */
class SyncContractTest {

    /** Where a copied column comes from: an event field (or how events carry it) and the sync item's field. */
    record Copied(String column, String eventField, String syncField) {
    }

    /** Fields every event has (the envelope), or that the event's type carries rather than a payload field. */
    private static final String ENVELOPE_VERSION = "aggregateVersion";
    private static final String BY_EVENT_TYPE = "(the event's type)";

    private static final List<Class<?>> ACCOUNT_EVENTS = List.of(AccountCreated.class, AccountRenamed.class,
            AccountSuspended.class, AccountReactivated.class, AccountRemoved.class, AccountContentRightsAccepted.class);
    private static final List<Class<?>> VIDEO_EVENTS = List.of(VideoPublished.class, VideoUpdated.class,
            VideoDeleted.class);

    /** The copy tables of PLT-06 (copy_tables), column by column. */
    private static final List<Copied> USER_COPY = List.of(   // Engagement, Chat (ENG-01, CHT-01)
            new Copied("id", "userId", "user_id"),
            new Copied("username", "username", "username"),
            new Copied("first_name", "firstName", "first_name"),
            new Copied("last_name", "lastName", "last_name"),
            new Copied("role", "role", "role"),
            new Copied("status", BY_EVENT_TYPE, "status"),   // created, suspended, reactivated, removed
            new Copied("version", ENVELOPE_VERSION, "version"));
    private static final List<Copied> VENDOR_COPY = List.of(   // Video, name group (VID-01)
            new Copied("id", "userId", "user_id"),
            new Copied("channel_name", "vendorName", "vendor_name"),
            new Copied("status", BY_EVENT_TYPE, "status"),
            new Copied("rights_accepted", BY_EVENT_TYPE, "content_rights_accepted"),   // account.content_rights_accepted
            new Copied("name_version", ENVELOPE_VERSION, "version"));
    private static final List<Copied> VIDEO_COPY = List.of(   // Engagement, Chat (ENG-01, CHT-01)
            new Copied("video_id", "videoId", "video_id"),
            new Copied("vendor_id", "vendorId", "vendor_id"),
            new Copied("status", BY_EVENT_TYPE, "status"),   // published, deleted
            new Copied("title", "title", "title"),
            new Copied("version", ENVELOPE_VERSION, "version"),
            new Copied("channel_name", "channelName", "channel_name"),
            new Copied("channel_name_version", "channelNameVersion", "channel_name_version"));

    // --- AC-13: no email -----------------------------------------------------------------------

    @Test
    void noSyncReplyCarriesAnEmailAtAnyDepth() {   // AC-13
        List<Descriptor> replies = syncReplies();

        assertThat(replies).extracting(Descriptor::getFullName).containsExactlyInAnyOrder(
                "sparta.account.v1.AccountSyncPage", "sparta.video.v1.VideoSyncPage");
        for (Descriptor reply : replies) {
            assertThat(emailFields(reply))
                    .as("%s: sync replies must never carry email (NFR-PR-01)", reply.getFullName()).isEmpty();
        }
    }

    @Test
    void theEmailCheckFindsAnEmailWhereThereIsOne() {   // the check itself: Me does carry the user's own email
        assertThat(emailFields(Me.getDescriptor())).containsExactly("sparta.account.v1.Me.email");
        assertThat(emailFields(AccountSyncPage.getDescriptor())).isEmpty();
    }

    /** Every reply message of every *SyncService in the account and video protos. */
    private static List<Descriptor> syncReplies() {
        List<Descriptor> replies = new ArrayList<>();
        for (FileDescriptor file : List.of(AccountSyncPage.getDescriptor().getFile(),
                VideoSyncPage.getDescriptor().getFile())) {
            for (ServiceDescriptor service : file.getServices()) {
                if (service.getName().endsWith("SyncService")) {
                    for (MethodDescriptor method : service.getMethods()) {
                        replies.add(method.getOutputType());
                    }
                }
            }
        }
        return replies;
    }

    /** The full names of the fields whose name contains email, in the message and every message it holds. */
    private static List<String> emailFields(Descriptor message) {
        List<String> found = new ArrayList<>();
        collect(message, new HashSet<>(), found);
        return found;
    }

    private static void collect(Descriptor message, Set<String> seen, List<String> found) {
        if (!seen.add(message.getFullName())) {
            return;
        }
        for (FieldDescriptor field : message.getFields()) {
            if (field.getName().toLowerCase().contains("email")) {
                found.add(field.getFullName());
            }
            if (field.getJavaType() == FieldDescriptor.JavaType.MESSAGE) {
                collect(field.getMessageType(), seen, found);
            }
        }
    }

    // --- The copied fields: events and sync items match ----------------------------------------

    @Test
    void everyColumnOfUserCopyComesFromAccountsEventsAndFromAccountSyncItem() {
        assertMatches(USER_COPY, ACCOUNT_EVENTS, AccountSyncItem.getDescriptor());
    }

    @Test
    void everyColumnOfVendorCopyComesFromAccountsEventsAndFromAccountSyncItem() {
        assertMatches(VENDOR_COPY, ACCOUNT_EVENTS, AccountSyncItem.getDescriptor());
    }

    @Test
    void everyColumnOfVideoCopyComesFromVideosEventsAndFromVideoSyncItem() {
        assertMatches(VIDEO_COPY, VIDEO_EVENTS, VideoSyncItem.getDescriptor());
    }

    @Test
    void theChannelNameAVendorRenameSendsIsTheOneVideoCopyKeeps() {   // the channel group: account.renamed's vendorName
        assertThat(fields(List.of(AccountRenamed.class))).contains("vendorName");
        assertThat(fields(List.of(VideoPublished.class))).contains("channelName", "channelNameVersion");
    }

    @Test
    void theNamesMatchACheckThatWouldFailOnAMissingField() {   // the check itself
        Set<String> missing = problems(List.of(new Copied("email", "email", "email")), ACCOUNT_EVENTS,
                AccountSyncItem.getDescriptor());

        assertThat(missing).containsExactly("email: no event field email", "email: no sync field email");
    }

    private static void assertMatches(List<Copied> copy, List<Class<?>> events, Descriptor item) {
        assertThat(problems(copy, events, item)).as("copied columns without a source in %s", item.getName()).isEmpty();
    }

    private static Set<String> problems(List<Copied> copy, List<Class<?>> events, Descriptor item) {
        Set<String> eventFields = fields(events);
        Set<String> problems = new LinkedHashSet<>();
        for (Copied c : copy) {
            boolean fromEvents = c.eventField().equals(BY_EVENT_TYPE)
                    || (c.eventField().equals(ENVELOPE_VERSION) && fields(List.of(Envelope.class)).contains(ENVELOPE_VERSION))
                    || eventFields.contains(c.eventField());
            if (!fromEvents) {
                problems.add(c.column() + ": no event field " + c.eventField());
            }
            if (item.findFieldByName(c.syncField()) == null) {
                problems.add(c.column() + ": no sync field " + c.syncField());
            }
        }
        return problems;
    }

    /** The payload fields of the given generated event records. */
    private static Set<String> fields(List<Class<?>> records) {
        Set<String> names = new HashSet<>();
        for (Class<?> record : records) {
            Arrays.stream(record.getRecordComponents()).map(RecordComponent::getName).forEach(names::add);
        }
        return names;
    }
}
