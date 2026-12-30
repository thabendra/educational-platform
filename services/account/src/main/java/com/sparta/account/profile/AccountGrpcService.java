package com.sparta.account.profile;

import java.util.UUID;
import java.util.function.Consumer;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import com.google.protobuf.Timestamp;
import com.sparta.account.admin.AccountStatusService;
import com.sparta.account.admin.AccountStatusService.StatusChange;
import com.sparta.account.admin.AdminListService;
import com.sparta.account.feedback.FeedbackAdminService;
import com.sparta.account.feedback.FeedbackService;
import com.sparta.account.grpc.Callers;
import com.sparta.account.jwt.Role;
import com.sparta.account.password.PasswordChangeService;
import com.sparta.account.password.PasswordChangeService.PasswordChanged;
import com.sparta.account.user.User;
import com.sparta.account.vendor.VendorService;
import com.sparta.contracts.account.v1.AccountChanged;
import com.sparta.contracts.account.v1.AccountServiceGrpc;
import com.sparta.contracts.account.v1.AdminHome;
import com.sparta.contracts.account.v1.ChangePasswordRequest;
import com.sparta.contracts.account.v1.ChangePasswordResponse;
import com.sparta.contracts.account.v1.CreateVendorRequest;
import com.sparta.contracts.account.v1.Customer;
import com.sparta.contracts.account.v1.FeedbackItem;
import com.sparta.contracts.account.v1.ListAccountsRequest;
import com.sparta.contracts.account.v1.ListActionLogRequest;
import com.sparta.contracts.account.v1.ListActionLogResponse;
import com.sparta.contracts.account.v1.ListCustomersResponse;
import com.sparta.contracts.account.v1.ListFeedbackRequest;
import com.sparta.contracts.account.v1.ListFeedbackResponse;
import com.sparta.contracts.account.v1.ListVendorsResponse;
import com.sparta.contracts.account.v1.Me;
import com.sparta.contracts.account.v1.ReactivateAccountRequest;
import com.sparta.contracts.account.v1.RemoveVendorRequest;
import com.sparta.contracts.account.v1.RenameVendorRequest;
import com.sparta.contracts.account.v1.SubmitFeedbackRequest;
import com.sparta.contracts.account.v1.SubmitFeedbackResponse;
import com.sparta.contracts.account.v1.SuspendAccountRequest;
import com.sparta.contracts.account.v1.UpdateProfileRequest;
import com.sparta.contracts.account.v1.Vendor;
import com.sparta.contracts.common.v1.Empty;
import com.sparta.contracts.common.v1.IdRequest;
import com.sparta.platform.conventions.Idempotent;

import io.grpc.stub.StreamObserver;

/**
 * AccountService (contracts/proto/sparta/account/v1/account.proto), called by GraphQL only, for the user it acts for
 * ({@link Callers}). Methods of later specs answer UNIMPLEMENTED until they are built.
 *
 * <ul>
 *   <li>GetMe (ACC-11, GraphQL me and myProfile): any role, only their own data.</li>
 *   <li>UpdateProfile (ACC-11, GraphQL updateProfile): CUSTOMER only (FORBIDDEN otherwise, NFR-SE-04); FIELD_INVALID,
 *       USERNAME_TAKEN.</li>
 *   <li>AcceptContentRights (ACC-22, GraphQL acceptContentRights): VENDOR only; safe to repeat; the reply is Me, its
 *       mustAcceptContentRights false ({@link ProfileService}).</li>
 *   <li>ChangePassword (ACC-12, GraphQL changePassword): any role, their own password; FIELD_INVALID,
 *       PASSWORD_MISMATCH, INVALID_CURRENT_PASSWORD, ACCOUNT_LOCKED, PASSWORD_SAME_AS_CURRENT, UPLOAD_IN_PROGRESS
 *       ({@link PasswordChangeService}).</li>
 *   <li>RenameVendor (ACC-16, GraphQL renameVendor): SUPER_ADMIN only; FIELD_INVALID, NOT_FOUND, VENDOR_NAME_TAKEN;
 *       the reply's changed is false for the same name ({@link VendorService}).</li>
 *   <li>GetAdminHome (ACC-20, GraphQL adminHome): SUPER_ADMIN only; the customers and vendors but the removed
 *       ones, and the NEW feedback items, in one statement ({@link AdminListService}).</li>
 *   <li>ListFeedback, GetFeedback, MarkFeedbackReviewed (ACC-20, GraphQL feedbackItems, feedbackItem,
 *       markFeedbackReviewed): SUPER_ADMIN only; FIELD_INVALID (a filter, page, pageSize), NOT_FOUND; Reviewed is
 *       safe to repeat ({@link FeedbackAdminService}).</li>
 *   <li>SubmitFeedback (ACC-19, GraphQL submitFeedback): CUSTOMER only; FIELD_INVALID, FEEDBACK_LIMIT; a repeat
 *       of the idempotency_key gives the first id ({@link FeedbackService}).</li>
 *   <li>ListActionLog (ACC-18, GraphQL actionLog): SUPER_ADMIN only; FIELD_INVALID (targetId, page, pageSize);
 *       newest first, the names as they are now ({@link AdminListService}).</li>
 *   <li>RemoveVendor (ACC-17, GraphQL removeVendor): SUPER_ADMIN only; FIELD_INVALID, NOT_FOUND,
 *       NAME_CONFIRMATION_MISMATCH; already removed → changed false ({@link VendorService}).</li>
 *   <li>CreateVendor, ResendVendorInvite (ACC-15, GraphQL createVendor, resendVendorInvite): SUPER_ADMIN only;
 *       CreateVendor is idempotent by its idempotency_key, kept in Account Redis (decision D58 a); the link is emailed
 *       at once ({@link VendorService}).</li>
 *   <li>SuspendAccount, ReactivateAccount (ACC-14, ACC-16; GraphQL suspendCustomer, reactivateCustomer, suspendVendor,
 *       reactivateVendor): SUPER_ADMIN only; FIELD_INVALID, NOT_FOUND ({@link AccountStatusService}).</li>
 *   <li>ListCustomers, GetCustomer, ListVendors (ACC-13, GraphQL customers, customer, vendors): SUPER_ADMIN only;
 *       FIELD_INVALID, NOT_FOUND ({@link AdminListService}).</li>
 * </ul>
 *
 * <p>Errors are the platform's mapping of SpartaException: UNAUTHENTICATED, PERMISSION_DENIED (FORBIDDEN), and
 * UNAVAILABLE (SERVICE_UNAVAILABLE) when the database is down.
 */
@Service
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
public class AccountGrpcService extends AccountServiceGrpc.AccountServiceImplBase {

    private final ProfileService profiles;
    private final AdminListService admin;
    private final PasswordChangeService passwords;
    private final AccountStatusService statuses;
    private final VendorService vendors;
    private final FeedbackService feedback;
    private final FeedbackAdminService feedbackAdmin;

    public AccountGrpcService(ProfileService profiles, AdminListService admin, PasswordChangeService passwords,
            AccountStatusService statuses, VendorService vendors, FeedbackService feedback,
            FeedbackAdminService feedbackAdmin) {
        this.profiles = profiles;
        this.admin = admin;
        this.passwords = passwords;
        this.statuses = statuses;
        this.vendors = vendors;
        this.feedback = feedback;
        this.feedbackAdmin = feedbackAdmin;
    }

    @Override
    public void getMe(Empty request, StreamObserver<Me> reply) {
        reply.onNext(me(profiles.me(Callers.user())));
        reply.onCompleted();
    }

    @Override
    public void updateProfile(UpdateProfileRequest request, StreamObserver<Me> reply) {
        User saved = profiles.update(Callers.user(Role.CUSTOMER), request.getFirstName(), request.getLastName(),
                request.getUsername());
        reply.onNext(me(saved));
        reply.onCompleted();
    }

    @Override
    public void acceptContentRights(Empty request, StreamObserver<Me> reply) {
        reply.onNext(me(profiles.acceptContentRights(Callers.user(Role.VENDOR))));
        reply.onCompleted();
    }

    /** Not idempotent: each change ends every session. The reply's tokens are this device's new ones. */
    @Override
    public void changePassword(ChangePasswordRequest request, StreamObserver<ChangePasswordResponse> reply) {
        PasswordChanged changed = passwords.change(Callers.user(), request.getCurrentPassword(),
                request.getNewPassword(), request.getNewPasswordConfirm(), request.getRefreshToken());
        reply.onNext(ChangePasswordResponse.newBuilder()
                .setChangedAt(Timestamp.newBuilder().setSeconds(changed.changedAt().getEpochSecond())
                        .setNanos(changed.changedAt().getNano()))
                .setAccessToken(changed.tokens().access().token())
                .setRefreshToken(changed.tokens().refreshToken())
                .build());
        reply.onCompleted();
    }

    /**
     * The same idempotency_key again gives the first reply (AC-7). Redis, not the database, keeps the key: the vendor
     * is committed before the email goes out, and a failed email must not undo the vendor (AC-3).
     */
    @Override
    @Idempotent(scope = "account.createVendor", store = Idempotent.Store.REDIS)
    public void createVendor(CreateVendorRequest request, StreamObserver<Vendor> reply) {
        reply.onNext(vendors.create(Callers.user(Role.SUPER_ADMIN), request.getVendorName(), request.getEmail()));
        reply.onCompleted();
    }

    /** Safe to repeat: the same name again gives changed false and writes nothing (FR-VM-10). */
    @Override
    public void renameVendor(RenameVendorRequest request, StreamObserver<Vendor> reply) {
        reply.onNext(vendors.rename(Callers.user(Role.SUPER_ADMIN), request.getAccountId(), request.getNewName()));
        reply.onCompleted();
    }

    /** Safe to repeat: a removed vendor gives changed false (FR-VM-10). */
    @Override
    public void removeVendor(RemoveVendorRequest request, StreamObserver<Vendor> reply) {
        reply.onNext(vendors.remove(Callers.user(Role.SUPER_ADMIN), request.getAccountId(), request.getTypedName()));
        reply.onCompleted();
    }

    @Override
    public void resendVendorInvite(IdRequest request, StreamObserver<Vendor> reply) {
        reply.onNext(vendors.resend(Callers.user(Role.SUPER_ADMIN), request.getId()));
        reply.onCompleted();
    }

    /** Safe to repeat: an account already suspended gives changed false and writes nothing (FR-CM-09). */
    @Override
    public void suspendAccount(SuspendAccountRequest request, StreamObserver<AccountChanged> reply) {
        StatusChange change = statuses.suspend(Callers.user(Role.SUPER_ADMIN), request.getAccountId(),
                request.getReason(), role(request.getExpectedRole()));
        reply.onNext(changed(change));
        reply.onCompleted();
    }

    /** Safe to repeat: an account already active gives changed false and writes nothing. */
    @Override
    public void reactivateAccount(ReactivateAccountRequest request, StreamObserver<AccountChanged> reply) {
        StatusChange change = statuses.reactivate(Callers.user(Role.SUPER_ADMIN), request.getAccountId(),
                role(request.getExpectedRole()));
        reply.onNext(changed(change));
        reply.onCompleted();
    }

    /** The proto's role as Account's; unset or unknown is null (NOT_FOUND: no account has it). */
    private static Role role(com.sparta.contracts.common.v1.Role role) {
        return switch (role) {
            case CUSTOMER -> Role.CUSTOMER;
            case VENDOR -> Role.VENDOR;
            case SUPER_ADMIN -> Role.SUPER_ADMIN;
            default -> null;
        };
    }

    private static AccountChanged changed(StatusChange change) {
        AccountChanged.Builder reply = AccountChanged.newBuilder().setChanged(change.changed());
        if (change.vendor() != null) {
            Vendor vendor = change.vendor();
            return reply.setAccountId(vendor.getId()).setRole(com.sparta.contracts.common.v1.Role.VENDOR)
                    .setStatus(vendor.getStatus()).setVendor(vendor).build();
        }
        Customer customer = change.customer();
        return reply.setAccountId(customer.getId()).setRole(com.sparta.contracts.common.v1.Role.CUSTOMER)
                .setStatus(customer.getStatus()).setCustomer(customer).build();
    }

    @Override
    public void listCustomers(ListAccountsRequest request, StreamObserver<ListCustomersResponse> reply) {
        Callers.user(Role.SUPER_ADMIN);
        reply.onNext(admin.customers(request));
        reply.onCompleted();
    }

    @Override
    public void getCustomer(IdRequest request, StreamObserver<Customer> reply) {
        Callers.user(Role.SUPER_ADMIN);
        reply.onNext(admin.customer(request.getId()));
        reply.onCompleted();
    }

    /** Safe to repeat: the same idempotency_key gives the first item's id (FR-FB-03). */
    @Override
    public void submitFeedback(SubmitFeedbackRequest request, StreamObserver<SubmitFeedbackResponse> reply) {
        UUID id = feedback.submit(Callers.user(Role.CUSTOMER), request);
        reply.onNext(SubmitFeedbackResponse.newBuilder().setFeedbackId(id.toString()).build());
        reply.onCompleted();
    }

    @Override
    public void getAdminHome(Empty request, StreamObserver<AdminHome> reply) {
        Callers.user(Role.SUPER_ADMIN);
        reply.onNext(admin.home());
        reply.onCompleted();
    }

    @Override
    public void listFeedback(ListFeedbackRequest request, StreamObserver<ListFeedbackResponse> reply) {
        Callers.user(Role.SUPER_ADMIN);
        reply.onNext(feedbackAdmin.list(request));
        reply.onCompleted();
    }

    @Override
    public void getFeedback(IdRequest request, StreamObserver<FeedbackItem> reply) {
        Callers.user(Role.SUPER_ADMIN);
        reply.onNext(feedbackAdmin.get(request.getId()));
        reply.onCompleted();
    }

    /** Safe to repeat: an item already REVIEWED is returned unchanged (FR-FB-05). */
    @Override
    public void markFeedbackReviewed(IdRequest request, StreamObserver<FeedbackItem> reply) {
        reply.onNext(feedbackAdmin.markReviewed(Callers.user(Role.SUPER_ADMIN), request.getId()));
        reply.onCompleted();
    }

    @Override
    public void listActionLog(ListActionLogRequest request, StreamObserver<ListActionLogResponse> reply) {
        Callers.user(Role.SUPER_ADMIN);
        reply.onNext(admin.actionLog(request));
        reply.onCompleted();
    }

    @Override
    public void listVendors(ListAccountsRequest request, StreamObserver<ListVendorsResponse> reply) {
        Callers.user(Role.SUPER_ADMIN);
        reply.onNext(admin.vendors(request));
        reply.onCompleted();
    }

    /**
     * Me by role (FR-PF-01, FR-PF-06): a customer's username and names; a vendor's channel name and whether the content
     * rights are still to accept (ACC-22); the Super Admin only the email. The email, always: it is the user's own.
     */
    static Me me(User user) {
        Me.Builder me = Me.newBuilder().setId(user.getId().toString())
                .setRole(com.sparta.contracts.common.v1.Role.valueOf(user.getRole().name()))
                .setEmail(user.getEmail());
        switch (user.getRole()) {
            case CUSTOMER -> {
                set(user.getUsername(), me::setUsername);
                set(user.getFirstName(), me::setFirstName);
                set(user.getLastName(), me::setLastName);
            }
            case VENDOR -> {
                set(user.getVendorName(), me::setVendorName);
                me.setMustAcceptContentRights(user.getRightsAcceptedAt() == null);
            }
            case SUPER_ADMIN -> { }
        }
        return me.build();
    }

    /** A proto setter refuses null: an unset optional field stays unset. */
    private static void set(String value, Consumer<String> setter) {
        if (value != null) {
            setter.accept(value);
        }
    }
}
