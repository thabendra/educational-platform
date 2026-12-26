package com.sparta.platform.conventions;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Arrays;
import java.util.List;

import com.sparta.platform.core.error.ErrorCode;
import com.sparta.platform.core.error.SpartaException;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class PageArgsTest {

    static void assertFieldInvalid(Runnable call, String field) {
        assertThatThrownBy(call::run)
                .isInstanceOfSatisfying(SpartaException.class, e -> {
                    assertThat(e.code()).isEqualTo(ErrorCode.FIELD_INVALID);
                    assertThat(e.field()).isEqualTo(field);
                });
    }

    @Nested
    class Cursor {

        @Test
        void noFirstTakesTheListsDefault() {
            assertThat(PageArgs.cursor(null, null, 12, 50).first()).isEqualTo(12);
        }

        @Test
        void firstAboveTheMaximumIsCapped() {
            assertThat(PageArgs.cursor(1000, null, 12, 30).first()).isEqualTo(30);
        }

        @Test
        void firstWithinTheRangeIsKept() {
            assertThat(PageArgs.cursor(7, null, 12, 50).first()).isEqualTo(7);
        }

        @ParameterizedTest
        @ValueSource(ints = {0, -1})
        void firstBelowOneIsFieldInvalid(int first) {
            assertFieldInvalid(() -> PageArgs.cursor(first, null, 12, 50), "first");
        }

        @Test
        void oneRowMoreIsFetchedToKnowIfThereIsANextPage() {
            assertThat(PageArgs.cursor(20, null, 20, 50).fetchSize()).isEqualTo(21);
        }

        @Test
        void noCursorOrAnEmptyOneStartsFromTheTop() {
            CursorCodec codec = new CursorCodec(CursorCodecTest.K1, null);

            assertThat(PageArgs.cursor(null, null, 20, 50).position(codec, "f")).isEmpty();
            assertThat(PageArgs.cursor(null, "", 20, 50).after()).isNull();
            assertThat(PageArgs.cursor(null, "", 20, 50).position(codec, "f")).isEmpty();
        }

        @Test
        void aCursorIsDecodedWithTheListsFilter() {
            CursorCodec codec = new CursorCodec(CursorCodecTest.K1, null);
            String filter = CursorCodec.filterHash("a");
            String cursor = codec.encode(List.of("5"), "id-1", filter);

            var page = PageArgs.cursor(null, cursor, 20, 50);

            assertThat(page.position(codec, filter)).hasValueSatisfying(p -> {
                assertThat(p.sortValues()).containsExactly("5");
                assertThat(p.lastId()).isEqualTo("id-1");
            });
            assertThatThrownBy(() -> page.position(codec, CursorCodec.filterHash("b")))
                    .isInstanceOfSatisfying(SpartaException.class,
                            e -> assertThat(e.code()).isEqualTo(ErrorCode.INVALID_CURSOR));
        }

        @ParameterizedTest
        @CsvSource({"0,10", "10,0", "11,10", "20,51", "-1,-1"})
        void aWrongDefaultOrMaximumIsAProgrammingError(int defaultFirst, int maxFirst) {
            assertThatThrownBy(() -> PageArgs.cursor(null, null, defaultFirst, maxFirst))
                    .isInstanceOf(IllegalArgumentException.class);
        }

        @Test
        void theLargestMaximumIsFifty() {
            assertThat(PageArgs.cursor(99, null, 20, PageArgs.MAX_FIRST).first()).isEqualTo(50);
        }
    }

    @Nested
    class Offset {

        @Test
        void noValuesMeanTheFirstPageOfTwenty() {
            var page = PageArgs.offset(null, null);

            assertThat(page.page()).isEqualTo(1);
            assertThat(page.pageSize()).isEqualTo(20);
            assertThat(page.offset()).isZero();
        }

        @Test
        void pageThreeOfTwentySkipsForty() {
            assertThat(PageArgs.offset(3, 20).offset()).isEqualTo(40);
        }

        @Test
        void aPageSizeAboveOneHundredIsCapped() {
            assertThat(PageArgs.offset(1, 500).pageSize()).isEqualTo(100);
        }

        @ParameterizedTest
        @ValueSource(ints = {0, -3})
        void aPageBelowOneIsFieldInvalid(int page) {
            assertFieldInvalid(() -> PageArgs.offset(page, 20), "page");
        }

        @ParameterizedTest
        @ValueSource(ints = {0, -3})
        void aPageSizeBelowOneIsFieldInvalid(int pageSize) {
            assertFieldInvalid(() -> PageArgs.offset(1, pageSize), "pageSize");
        }

        @Test
        void aHugePageNumberDoesNotOverflow() {
            assertThat(PageArgs.offset(Integer.MAX_VALUE, 100).offset())
                    .isEqualTo((Integer.MAX_VALUE - 1L) * 100);
        }

        @Test
        void totalPagesRoundsUp() {
            var page = PageArgs.offset(1, 20);

            assertThat(Arrays.asList(page.totalPages(0), page.totalPages(1), page.totalPages(20),
                    page.totalPages(21), page.totalPages(95))).containsExactly(0, 1, 1, 2, 5);
        }

        @Test
        void aVeryLargeTotalIsCappedAtTheLargestInt() {
            assertThat(PageArgs.offset(1, 1).totalPages(Long.MAX_VALUE)).isEqualTo(Integer.MAX_VALUE);
            assertThat(PageArgs.offset(1, 100).totalPages(Long.MAX_VALUE)).isEqualTo(Integer.MAX_VALUE);
        }

        @Test
        void aNegativeTotalIsAProgrammingError() {
            assertThatThrownBy(() -> PageArgs.offset(1, 20).totalPages(-1))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }
}
