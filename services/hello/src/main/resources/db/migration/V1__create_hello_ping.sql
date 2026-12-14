-- hello_ping: the one table of the hello sample service (PLT-01 test data).
CREATE TABLE hello_ping (
    id         uuid        PRIMARY KEY,
    note       text        NOT NULL,
    created_at timestamptz NOT NULL
);
