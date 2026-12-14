package com.sparta.hellobroken;

import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

/**
 * Maps hello_ping with a column that does not exist (AC-9). It lives outside com.sparta.hello so only
 * the test that asks for it scans it.
 */
@Entity
@Table(name = "hello_ping")
public class BrokenPing {

    @Id
    UUID id;

    @Column(name = "no_such_column")
    String missing;
}
