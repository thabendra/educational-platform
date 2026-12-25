package com.sparta.platform.conventions;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

import jakarta.validation.Constraint;
import jakarta.validation.ConstraintValidator;
import jakarta.validation.ConstraintValidatorContext;
import jakarta.validation.Payload;

/**
 * CON-04: text length in characters (code points), counted after TextNormalizer trimmed it. Use it instead of
 * {@code @Size} on text: {@code @Size} counts UTF-16 units, so one emoji would count as 2. Null is valid (add
 * {@code @NotNull} for a required field). A failure is 400 FIELD_INVALID naming the field.
 */
@Documented
@Constraint(validatedBy = TextLength.Validator.class)
@Retention(RetentionPolicy.RUNTIME)
@Target({ElementType.FIELD, ElementType.PARAMETER, ElementType.METHOD, ElementType.RECORD_COMPONENT,
        ElementType.TYPE_USE})
public @interface TextLength {

    int min() default 0;

    int max() default Integer.MAX_VALUE;

    String message() default "must be {min} to {max} characters";

    Class<?>[] groups() default {};

    Class<? extends Payload>[] payload() default {};

    /** Counts code points. */
    class Validator implements ConstraintValidator<TextLength, CharSequence> {

        private int min;
        private int max;

        @Override
        public void initialize(TextLength length) {
            if (length.min() < 0 || length.max() < length.min()) {
                throw new IllegalArgumentException("@TextLength needs 0 <= min <= max");
            }
            min = length.min();
            max = length.max();
        }

        @Override
        public boolean isValid(CharSequence value, ConstraintValidatorContext context) {
            if (value == null) {
                return true;
            }
            int length = Character.codePointCount(value, 0, value.length());
            return length >= min && length <= max;
        }
    }
}
