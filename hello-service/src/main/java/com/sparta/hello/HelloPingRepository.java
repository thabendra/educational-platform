package com.sparta.hello;

import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;

public interface HelloPingRepository extends JpaRepository<HelloPing, UUID> {
}
