package com.sparta.hello;

import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;

import com.sparta.platform.core.data.BaseEntity;

/**
 * One row of the hello_ping sample table. It shows the PLT-03 shape every entity uses: BaseEntity gives
 * id, created_at, updated_at and version; the service makes the id with Ids.newId(); the database fills
 * the times.
 */
@Entity
@Table(name = "hello_ping")
public class HelloPing extends BaseEntity {

    @Column(name = "note", nullable = false)
    private String note;

    protected HelloPing() {
    }

    public HelloPing(UUID id, String note) {
        super(id);
        this.note = note;
    }

    public String getNote() {
        return note;
    }

    public void changeNote(String note) {
        this.note = note;
    }
}
