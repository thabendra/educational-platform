-- Only for the @Idempotent tests of platform-web (com.sparta.platform.idempotency): the rows a test create
-- operation writes, with a unique name so a second create of the same name is USERNAME_TAKEN.
CREATE TABLE test_account (
    id         uuid        NOT NULL,
    name       varchar(50) NOT NULL,
    team       varchar(50) NOT NULL DEFAULT '',
    created_at timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT test_account_pk PRIMARY KEY (id),
    CONSTRAINT test_account_name_uk UNIQUE (name)
);
