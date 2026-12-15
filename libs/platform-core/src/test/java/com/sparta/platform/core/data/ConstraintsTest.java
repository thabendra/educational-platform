package com.sparta.platform.core.data;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import com.sparta.platform.core.data.ExampleApplication.ExampleTag;
import com.sparta.platform.core.data.ExampleApplication.ExampleTagRepository;
import com.sparta.platform.core.id.Ids;

/** Constraints.violated on a real PostgreSQL, through JPA and through plain JDBC. */
@SpringBootTest(classes = ExampleApplication.class)
class ConstraintsTest {

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry r) {
        JpaTestSupport.register(r);
    }

    @Autowired
    ExampleTagRepository tags;

    @Autowired
    JdbcTemplate jdbc;

    @Test
    void aCaseInsensitiveUniqueIndexIsNamedThroughJpa() {
        String label = "Rock-" + Ids.newId();
        tags.save(new ExampleTag(Ids.newId(), label, code()));

        var e = catchThrowableOfType(DataIntegrityViolationException.class,
                () -> tags.save(new ExampleTag(Ids.newId(), label.toLowerCase(), code())));

        assertThat(Constraints.violated(e, "example_tag_label_uk")).isTrue();
        assertThat(Constraints.violated(e, "example_tag_code_uk")).isFalse();
        assertThat(Constraints.name(e)).contains("example_tag_label_uk");
    }

    @Test
    void aUniqueConstraintIsNamedThroughJdbc() {
        String code = code();
        insert("a-" + Ids.newId(), code);

        var e = catchThrowableOfType(DataIntegrityViolationException.class, () -> insert("b-" + Ids.newId(), code));

        assertThat(Constraints.violated(e, "example_tag_code_uk")).isTrue();
        assertThat(Constraints.violated(e, "EXAMPLE_TAG_CODE_UK")).isTrue();
        assertThat(Constraints.violated(e, "example_tag_label_uk")).isFalse();
    }

    @Test
    void aViolationWithoutANamedConstraintMatchesNothing() {
        var e = catchThrowableOfType(DataIntegrityViolationException.class, () -> insert(null, code()));

        assertThat(Constraints.name(e)).isEmpty();
        assertThat(Constraints.violated(e, "example_tag_label_uk")).isFalse();
    }

    @Test
    void anExceptionWithNoDatabaseCauseMatchesNothing() {
        var e = new DataIntegrityViolationException("no cause");

        assertThat(Constraints.name(e)).isEmpty();
        assertThat(Constraints.violated(e, "example_tag_code_uk")).isFalse();
    }

    private void insert(String label, String code) {
        jdbc.update("INSERT INTO example_tag (id, label, code) VALUES (?, ?, ?)", Ids.newId(), label, code);
    }

    private static String code() {
        return Ids.newId().toString().substring(24);
    }
}
