package com.sparta.platform.core.data;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sparta.platform.core.error.ErrorCode;
import com.sparta.platform.core.error.SpartaException;

import org.junit.jupiter.api.Test;

class OptimisticUpdateTest {

    @Test
    void oneRowIsFine() {
        assertThatCode(() -> OptimisticUpdate.requireOneRow(1)).doesNotThrowAnyException();
    }

    @Test
    void noRowIsAnEditConflict() {
        assertThatThrownBy(() -> OptimisticUpdate.requireOneRow(0))
                .isInstanceOfSatisfying(SpartaException.class, e -> assertThat(e.code()).isEqualTo(ErrorCode.EDIT_CONFLICT))
                .hasMessage("EDIT_CONFLICT");
    }

    @Test
    void manyRowsIsABug() {
        assertThatThrownBy(() -> OptimisticUpdate.requireOneRow(2))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("2");
    }
}
