-- users: every account of every role (ACC-03, §8.6). ACC-03 creates the table; ACC-04 writes the first rows.
-- Emails, usernames and vendor names are unique ignoring capital letters: the unique indexes are on lower(...),
-- and the email one covers every account, removed ones too, so a removed account's email stays reserved (CR-10).
CREATE TABLE users (
    id                 uuid         NOT NULL,
    role               varchar(16)  NOT NULL,
    status             varchar(16)  NOT NULL,
    email              varchar(254) NOT NULL,
    username           varchar(30),
    first_name         varchar(50),
    last_name          varchar(50),
    vendor_name        varchar(50),
    password_hash      varchar(255),
    rights_accepted_at timestamptz,
    last_login_at      timestamptz,
    suspension_reason  varchar(500),
    suspended_at       timestamptz,
    created_at         timestamptz  NOT NULL DEFAULT now(),
    updated_at         timestamptz  NOT NULL DEFAULT now(),
    version            bigint       NOT NULL DEFAULT 0,
    CONSTRAINT users_pk PRIMARY KEY (id),
    CONSTRAINT users_role_ck CHECK (role IN ('CUSTOMER', 'VENDOR', 'SUPER_ADMIN')),
    CONSTRAINT users_status_ck CHECK (status IN ('INVITED', 'ACTIVE', 'SUSPENDED', 'REMOVED')),
    -- A customer has a username and both names (FR-SU-01); a vendor has a vendor name (FR-VM-04).
    CONSTRAINT users_customer_fields_ck CHECK (role <> 'CUSTOMER'
        OR (username IS NOT NULL AND first_name IS NOT NULL AND last_name IS NOT NULL)),
    CONSTRAINT users_vendor_fields_ck CHECK (role <> 'VENDOR' OR vendor_name IS NOT NULL),
    CONSTRAINT users_version_ck CHECK (version >= 0)
);

-- Also the index for login and the sign-up check, both of which look an email up in lower case.
CREATE UNIQUE INDEX users_email_uk ON users (lower(email));
CREATE UNIQUE INDEX users_username_uk ON users (lower(username)) WHERE username IS NOT NULL;
CREATE UNIQUE INDEX users_vendor_name_uk ON users (lower(vendor_name)) WHERE vendor_name IS NOT NULL;

-- The Customers and Vendors pages (ACC-13, BFF-05): one role, one status, newest first.
CREATE INDEX users_role_status_created_idx ON users (role, status, created_at);
