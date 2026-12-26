# libs/platform-core

The shared base every SPARTA service's data and errors are built on (PLT-03). Services get it through
`libs/platform-starter`, which depends on it; nothing else needs adding.

| Part | What it is |
|------|------------|
| `Ids.newId()` | A UUIDv7 (time-ordered, 74 random bits). Every id, also event ids. Made in the service before saving. |
| `BaseEntity` | The common columns `id`, `created_at`, `updated_at`, `version`. One INSERT for a new row, no SELECT first. |
| `OptimisticUpdate.requireOneRow(count)` | The version check for native SQL updates: 0 rows → `EDIT_CONFLICT`. |
| `Constraints.violated(e, name)` | Which unique key or check a failed write broke, so a feature can give its own error code. |
| `SpartaException` | The one way to report a business error: an `ErrorCode`, the field, and details. |
| `ErrorCode` | Generated at build time from `contracts/errors/error-catalogue.yaml`; a code that is not in the catalogue cannot be used. `httpStatus()`, `grpcCode()`, `message()`, `retry()`. |
| `RestErrorMapper`, `GrpcErrorMapper` | Turn an error into the REST `Error` body, or into a gRPC status and back. The starter calls them for you. |
| `db/common` | Shared SQL every service's Flyway runs first (`V0_1__sparta_set_updated_at.sql`: the `updated_at` and `version` trigger). |

## SQL conventions

Every service follows these (PLT-03 `sql_conventions`, §8.2, §8.3, A-29).

- **Names**: snake_case; table names as in §8, new tables plural; every id column is `uuid`.
- **Ids**: a UUIDv7 made by the service (`Ids.newId()`), stored as `uuid`. Ids of other services' rows
  are plain `uuid` columns with no foreign key. Names (username, email, channel name) are never ids.
  A row that is one per pair has the pair as its primary key (for example `likes (user_id, video_id)`)
  and no `id` and no `version`.
- **Common columns** on every changing table, in this order after the table's own key:
  ```sql
  created_at  timestamptz NOT NULL DEFAULT now(),
  updated_at  timestamptz NOT NULL DEFAULT now(),
  version     bigint      NOT NULL DEFAULT 0 CHECK (version >= 0)
  ```
  Not on outbox, processed_events or pair rows. The application never writes `created_at` or
  `updated_at`: the column default and the trigger do (A-29).
- **Trigger** on each changing table:
  ```sql
  CREATE TRIGGER <table>_set_updated_at BEFORE UPDATE ON <table>
    FOR EACH ROW EXECUTE FUNCTION sparta_set_updated_at();
  ```
  It sets `updated_at = now()` and refuses (SQLSTATE `P0001`) any UPDATE that does not raise `version`.
- **Constraint names**: `<table>_pk`, `<table>_<cols>_uk`, `<table>_<cols>_ck`, `<table>_<cols>_idx`.
  No foreign keys across services; inside one service `<table>_<col>_fk`.
- **Case-insensitive unique values**: a unique index on `lower(col)`, named `<table>_<col>_uk`.
- **Browser retry ids**: a column `client_id uuid` plus `UNIQUE (<owner>_id, client_id)`.
- **Migration numbers**: a spec names a migration by purpose (`V3__users_password_changed_at.sql`); the
  number in the spec is a suggestion. Take the next free number in that service: a service's own file
  may never get a number lower than one already applied (the migration upgrade check of every PR fails).
  Never edit a migration that has run anywhere: add a new one (see `services/hello`, V2). Library
  migrations (`V0_1` … `V0_6`) come first; Flyway reads `classpath:db/common`, then `classpath:db/migration`.
  A library migration added later (V0_6 in a service that already ran V1–V3) still runs: Flyway
  `outOfOrder` is on, and only `V0_x` files may use it.
- **Times**: `timestamptz`, UTC. Java type `Instant`.

Example table:

```sql
CREATE TABLE example (
  id          uuid PRIMARY KEY,               -- constraint example_pk
  name        varchar(50) NOT NULL,
  created_at  timestamptz NOT NULL DEFAULT now(),
  updated_at  timestamptz NOT NULL DEFAULT now(),
  version     bigint      NOT NULL DEFAULT 0 CHECK (version >= 0)
);
CREATE TRIGGER example_set_updated_at BEFORE UPDATE ON example
  FOR EACH ROW EXECUTE FUNCTION sparta_set_updated_at();
```

## How to use it

### An entity

```java
@Entity
@Table(name = "hello_ping")
public class HelloPing extends BaseEntity {

    @Column(name = "note", nullable = false)
    private String note;

    protected HelloPing() {                    // for Hibernate
    }

    public HelloPing(UUID id, String note) {
        super(id);                             // the id is never null: use Ids.newId()
        this.note = note;
    }
}

pings.save(new HelloPing(Ids.newId(), "hi"));  // one INSERT; createdAt, updatedAt filled; version 0
```

### An edit: the client sends the version it last saw

```java
@PutMapping("/pings/{id}")
@Transactional
public Ping changePing(@PathVariable UUID id, @Valid @RequestBody ChangePing body) {
    HelloPing ping = pings.findById(id).orElseThrow(() -> new SpartaException(ErrorCode.NOT_FOUND));
    if (ping.getVersion() != body.version()) {
        throw new SpartaException(ErrorCode.EDIT_CONFLICT);       // someone saved first
    }
    ping.changeNote(body.note());
    return Ping.of(pings.saveAndFlush(ping));                     // UPDATE … WHERE id = ? AND version = ?
}
```

If two saves pass the check at the same moment, Hibernate's own version check stops the second, and the
starter replies `409 EDIT_CONFLICT` as well. Nothing is overwritten. Saving an entity with no field
changed sends no UPDATE and keeps the version.

### A native UPDATE (ON CONFLICT, counters)

The statement raises the version itself and, when it checks, names the expected one:

```java
OptimisticUpdate.requireOneRow(jdbc.update(
    "UPDATE videos SET title = ?, version = version + 1 WHERE id = ? AND version = ?", title, id, expected));
```

0 rows → `SpartaException(EDIT_CONFLICT)`, and the transaction rolls back. Places where the requirements
say "last save wins" (FR-PF-09) raise the version without the `AND version = ?`. An UPDATE that forgets
`version = version + 1` is refused by the trigger. A counter that changes often belongs in its own
one-to-one table (for example `video_stats`, key `video_id`), so it never conflicts with edits of the row.

### A unique key → your own error code

```java
try {
    users.saveAndFlush(user);
} catch (DataIntegrityViolationException e) {
    if (Constraints.violated(e, "users_email_uk")) {
        throw new SpartaException(ErrorCode.EMAIL_ALREADY_REGISTERED, "email", null);
    }
    throw e;                                   // not ours: 500 INTERNAL_ERROR, constraint name logged only
}
```

### A browser retry id (NFR-DI-02)

The browser makes `clientId` once per create and sends it again on every retry. The retry finds the
first row instead of making a second, also when both arrive at the same moment:

```java
List<UUID> inserted = jdbc.queryForList("""
        INSERT INTO uploads (id, owner_id, client_id, title) VALUES (?, ?, ?, ?)
        ON CONFLICT (owner_id, client_id) DO NOTHING
        RETURNING id""", UUID.class, Ids.newId(), owner, clientId, title);
UUID id = inserted.isEmpty()
        ? jdbc.queryForObject("SELECT id FROM uploads WHERE owner_id = ? AND client_id = ?", UUID.class, owner, clientId)
        : inserted.getFirst();                 // return that row as if just created
```

A retry with different content gets the first row unchanged.

### An error

```java
throw new SpartaException(ErrorCode.USERNAME_TAKEN, "username", null);
throw new SpartaException(ErrorCode.RESEND_TOO_SOON, null, Map.of("retryAfterSec", 42));
```

- REST: status `code.httpStatus()`, body
  `{"error": {"code", "message", "field", "requestId", "details"}}`. The message is the catalogue text with
  `{name}` placeholders filled from the details ("You can request a new code in 42 seconds."). A missing
  value becomes empty and is logged as a WARN; clients act on the code, never on the text.
- gRPC: the catalogue's gRPC status with `google.rpc.ErrorInfo` (reason = the code, domain `sparta`,
  metadata `field`, and `details` as one JSON text, so numbers stay numbers).
- Nothing else from the exception (its message, cause, stack trace, SQL, constraint names) reaches a client.
- The exception's own message names only the code and the field, never the detail values.

A new code goes into `contracts/errors/error-catalogue.yaml` (with `http`, `grpc`, `message`, `retry`);
the next build has it in `ErrorCode`. A code missing its `http` or `grpc` value fails the build, and a
code removed from the catalogue fails the build of every service that still uses it.

### Calling another service over gRPC

```java
try {
    return accounts.getUser(request);
} catch (StatusRuntimeException e) {
    throw GrpcErrorMapper.toException(e);      // the same code the other service sent
}
```

A failure without SPARTA's `ErrorInfo` becomes `SERVICE_UNAVAILABLE` (`UNAVAILABLE`, `DEADLINE_EXCEEDED`:
the service is down or too slow) or `INTERNAL_ERROR` (anything else). A gRPC method that does not catch
it passes the code on to its own caller too.

### Times

Always `Instant`, always UTC: the JVM, JDBC and Hibernate run in UTC whatever the machine's zone, and JSON
times have exactly three digits of milliseconds and `Z`, for example `2026-11-22T10:15:30.123Z`.

## What the starter does for you

| When | Reply | Log |
|------|-------|-----|
| A `SpartaException` with a 4xx code | its code, field and details | `request.rejected` (INFO): errorCode, field, never the detail values |
| Hibernate's version check fails | `409 EDIT_CONFLICT` | `edit.conflict` (INFO): table, id |
| A constraint the feature did not handle | `500 INTERNAL_ERROR` | `constraint.unhandled` (ERROR): the constraint name, not the database's message |
| Any other exception | `500 INTERNAL_ERROR` (`503 SERVICE_UNAVAILABLE` when PostgreSQL or Redis is down) | `request.failed` (ERROR) with the stack trace |

Every error reply is counted in `sparta_errors_total{code, channel=rest|grpc}`.

## Tests

`./gradlew :libs:platform-core:test` (needs Docker: PostgreSQL in Testcontainers). The test-only tables
in `src/test/resources/db/migration` follow the conventions above and are good examples.
