package com.sparta.hello;

import java.time.Instant;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

/** One row of the hello_ping test table: proves the mapping check and the database path. */
@Entity
@Table(name = "hello_ping")
public class HelloPing {

    @Id
    private UUID id;

    @Column(name = "note", nullable = false)
    private String note;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    protected HelloPing() {
    }

    public HelloPing(UUID id, String note, Instant createdAt) {
        this.id = id;
        this.note = note;
        this.createdAt = createdAt;
    }

    public UUID getId() {
        return id;
    }

    public String getNote() {
        return note;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }
}
