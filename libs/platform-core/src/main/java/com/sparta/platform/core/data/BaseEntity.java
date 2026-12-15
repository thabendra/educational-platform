package com.sparta.platform.core.data;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Id;
import jakarta.persistence.MappedSuperclass;
import jakarta.persistence.PostLoad;
import jakarta.persistence.PostPersist;
import jakarta.persistence.Transient;
import jakarta.persistence.Version;

import org.hibernate.Hibernate;
import org.hibernate.annotations.Generated;
import org.hibernate.generator.EventType;
import org.springframework.data.domain.Persistable;

import com.sparta.platform.core.id.Ids;

/**
 * The common columns of every changing table (§8.3): id, created_at, updated_at, version.
 *
 * <ul>
 *   <li>{@code id}: a UUIDv7 the service makes with {@link Ids#newId()} before saving, so the row and
 *       its outbox event can share it.</li>
 *   <li>{@code created_at}, {@code updated_at}: written only by the database (column default and the
 *       {@code sparta_set_updated_at} trigger, A-29). Hibernate reads them back in the same INSERT or
 *       UPDATE statement ({@code RETURNING}), so no extra SELECT.</li>
 *   <li>{@code version}: 0 on insert, +1 on every change; a save checks it, so the second of two
 *       concurrent saves fails instead of overwriting the first.</li>
 * </ul>
 *
 * <p>Spring Data cannot tell from an assigned id whether a row is new, so it would SELECT before every
 * INSERT. {@link #isNew()} answers instead: true for an object made in Java, false once it is saved or
 * loaded. A new row is one INSERT and nothing else.
 */
@MappedSuperclass
public abstract class BaseEntity implements Persistable<UUID> {

    @Id
    @Column(name = "id", nullable = false, updatable = false)
    private UUID id;

    @Generated(event = EventType.INSERT)
    @Column(name = "created_at", nullable = false, insertable = false, updatable = false)
    private Instant createdAt;

    @Generated(event = {EventType.INSERT, EventType.UPDATE})
    @Column(name = "updated_at", nullable = false, insertable = false, updatable = false)
    private Instant updatedAt;

    @Version
    @Column(name = "version", nullable = false)
    private long version;

    @Transient
    private boolean isNew = true;

    /** For a new row: pass {@link Ids#newId()}. */
    protected BaseEntity(UUID id) {
        this.id = Objects.requireNonNull(id, "id: use Ids.newId()");
    }

    /** For Hibernate only, when it loads a row (it fills the fields itself). */
    protected BaseEntity() {
    }

    @Override
    public UUID getId() {
        return id;
    }

    /** Set by the database on insert; null on an object that is not saved yet. */
    public Instant getCreatedAt() {
        return createdAt;
    }

    /** Set by the database on insert and every update; null on an object that is not saved yet. */
    public Instant getUpdatedAt() {
        return updatedAt;
    }

    /** 0 after the insert, +1 after each change. Goes out in events as aggregateVersion. */
    public long getVersion() {
        return version;
    }

    @Override
    public boolean isNew() {
        return isNew;
    }

    @PostPersist
    @PostLoad
    void markNotNew() {
        this.isNew = false;
    }

    /**
     * Same row: same id and same entity class. Uses {@link #getId()}, not the field, because a Hibernate
     * proxy answers getId() without loading the row while its own fields stay empty.
     */
    @Override
    public boolean equals(Object other) {
        if (this == other) {
            return true;
        }
        if (!(other instanceof BaseEntity that) || Hibernate.getClass(this) != Hibernate.getClass(that)) {
            return false;
        }
        UUID mine = getId();
        return mine != null && mine.equals(that.getId());
    }

    /** The id never changes after the constructor, so it is a stable hash. */
    @Override
    public int hashCode() {
        return Objects.hashCode(getId());
    }

    @Override
    public String toString() {
        return Hibernate.getClass(this).getSimpleName() + "[id=" + getId() + "]";
    }
}
