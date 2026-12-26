package com.sparta.platform.conventions;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import jakarta.validation.Validation;
import jakarta.validation.Validator;
import jakarta.validation.ValidatorFactory;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;

/** CON-04: lengths are counted in characters (code points), not UTF-16 units. */
class TextLengthTest {

    private static final ValidatorFactory FACTORY = Validation.buildDefaultValidatorFactory();
    private static final Validator VALIDATOR = FACTORY.getValidator();

    record Name(@TextLength(min = 2, max = 3) String value) {
    }

    record Bad(@TextLength(min = 3, max = 2) String value) {
    }

    @AfterAll
    static void close() {
        FACTORY.close();
    }

    @Test
    void anEmojiCountsAsOneCharacter() {
        assertThat(VALIDATOR.validate(new Name("😀😀😀"))).as("3 emoji = 3").isEmpty();
        assertThat("😀😀😀").hasSize(6);   // what @Size would count
    }

    @Test
    void outsideTheRangeFails() {
        assertThat(VALIDATOR.validate(new Name("A"))).hasSize(1);
        assertThat(VALIDATOR.validate(new Name("Anna"))).hasSize(1)
                .first().satisfies(v -> assertThat(v.getPropertyPath().toString()).isEqualTo("value"));
        assertThat(VALIDATOR.validate(new Name("Ann"))).isEmpty();
    }

    @Test
    void nullIsValid() {
        assertThat(VALIDATOR.validate(new Name(null))).isEmpty();
    }

    @Test
    void aWrongRangeIsAProgrammingError() {
        assertThatThrownBy(() -> VALIDATOR.validate(new Bad("ab"))).hasRootCauseInstanceOf(IllegalArgumentException.class);
    }
}
