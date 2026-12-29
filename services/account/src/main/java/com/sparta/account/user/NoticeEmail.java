package com.sparta.account.user;

/**
 * The payload of Account's notice email rows (PLT-04's email:&lt;template&gt;, §5.6): password changed (ACC-10,
 * ACC-12), suspended and reactivated (ACC-14). {"to": ..., "templateData": {"name": ...}}: the SES template greets the
 * user by name and says nothing else of theirs (a suspension's reason is the Super Admin's only). The address is
 * private: toString never shows it.
 *
 * @param to           the account's email
 * @param templateData what the template may fill in
 */
public record NoticeEmail(String to, TemplateData templateData) {

    /** The name the email greets: a customer's first name, a vendor's channel name, or empty. */
    public record TemplateData(String name) {
    }

    /** The email to this account. */
    public static NoticeEmail to(User user) {
        return new NoticeEmail(user.getEmail(), new TemplateData(nameOf(user)));
    }

    static String nameOf(User user) {
        if (user.getFirstName() != null) {
            return user.getFirstName();
        }
        return user.getVendorName() == null ? "" : user.getVendorName();
    }

    @Override
    public String toString() {
        return "NoticeEmail[to=<hidden>]";
    }
}
