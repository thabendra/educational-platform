package com.sparta.platform.core.data;

import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;

import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;

/** A minimal JPA application over the test-only tables "example" and "example_tag". */
@SpringBootApplication
@EnableJpaRepositories(considerNestedRepositories = true)
class ExampleApplication {

    @Entity
    @Table(name = "example")
    static class Example extends BaseEntity {

        @Column(name = "name", nullable = false)
        private String name;

        protected Example() {
        }

        Example(UUID id, String name) {
            super(id);
            this.name = name;
        }

        String name() {
            return name;
        }

        void rename(String newName) {
            this.name = newName;
        }
    }

    @Entity
    @Table(name = "example_tag")
    static class ExampleTag extends BaseEntity {

        @Column(name = "label", nullable = false)
        private String label;

        @Column(name = "code", nullable = false)
        private String code;

        protected ExampleTag() {
        }

        ExampleTag(UUID id, String label, String code) {
            super(id);
            this.label = label;
            this.code = code;
        }
    }

    interface ExampleRepository extends JpaRepository<Example, UUID> {
    }

    interface ExampleTagRepository extends JpaRepository<ExampleTag, UUID> {
    }
}
