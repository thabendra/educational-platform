package com.sparta.account.user;

/** Where an account is in its life (§8.4); the users_status_ck values. */
public enum UserStatus {
    /** A vendor or Super Admin asked to set a password (ACC-15, ACC-21); no password yet. */
    INVITED,
    ACTIVE,
    /** Can't log in or refresh (FR-LI-11). */
    SUSPENDED,
    /** Gone, but its email stays reserved (CR-10); no password. */
    REMOVED
}
