package com.sparta.worker.thumbnail;

import static com.sparta.worker.thumbnail.TestImages.jpg;
import static com.sparta.worker.thumbnail.TestImages.plain;
import static com.sparta.worker.thumbnail.TestImages.png;
import static com.sparta.worker.thumbnail.TestImages.tiff;
import static org.assertj.core.api.Assertions.assertThat;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

import org.junit.jupiter.api.Test;

/** The Orientation tag is read from either byte order and either file type; anything broken or odd gives 1. */
class ThumbnailExifOrientationTest {

    static final byte[] JPG = jpg(plain(16, 16));
    static final byte[] PNG = png(plain(16, 16));

    @Test
    void theTagIsReadInBothByteOrdersFromAJpg() {
        for (int orientation = 1; orientation <= 8; orientation++) {
            assertThat(ExifOrientation.of(TestImages.withExif(JPG, tiff(true, orientation, "x"), false)))
                    .isEqualTo(orientation);
            assertThat(ExifOrientation.of(TestImages.withExif(JPG, tiff(false, orientation, "x"), true)))
                    .isEqualTo(orientation);
        }
    }

    @Test
    void theTagIsReadFromAPngsExifChunkBeforeTheImageData() {
        assertThat(ExifOrientation.of(TestImages.withChunk(PNG, "eXIf", tiff(false, 8, "x")))).isEqualTo(8);
        assertThat(ExifOrientation.of(TestImages.withChunkAtEnd(PNG, "eXIf", tiff(false, 8, "x")))).isEqualTo(1);
    }

    @Test
    void noExifOrNoTagIsAsStored() {
        assertThat(ExifOrientation.of(JPG)).isEqualTo(1);
        assertThat(ExifOrientation.of(PNG)).isEqualTo(1);
        assertThat(ExifOrientation.of(TestImages.withExif(JPG, tiff(true, 0, "only a text"), false))).isEqualTo(1);
        assertThat(ExifOrientation.of(new byte[0])).isEqualTo(1);
        assertThat(ExifOrientation.of("MZ not an image".getBytes(StandardCharsets.US_ASCII))).isEqualTo(1);
    }

    @Test
    void aWrongValueOrTypeIsAsStored() {
        assertThat(ExifOrientation.of(TestImages.withExif(JPG, tiff(true, 9, "x"), false))).isEqualTo(1);
        byte[] longType = tiff(false, 6, "x");
        ByteBuffer.wrap(longType).putShort(8 + 2 + 12 + 2, (short) 4);            // the Orientation entry as LONG
        assertThat(ExifOrientation.of(TestImages.withExif(JPG, longType, false))).isEqualTo(1);
    }

    @Test
    void brokenOffsetsAndLengthsAreAsStoredNeverAnError() {
        byte[] farIfd = tiff(false, 6, "x");
        ByteBuffer.wrap(farIfd).putInt(4, Integer.MAX_VALUE);                     // the first IFD past the end
        byte[] cutEntry = Arrays.copyOf(tiff(false, 6, "x"), 30);                 // ends inside the Orientation entry
        byte[] notTiff = tiff(false, 6, "x");
        notTiff[0] = 'X';
        byte[] notFortyTwo = tiff(false, 6, "x");
        notFortyTwo[3] = 43;
        for (byte[] block : new byte[][] {farIfd, cutEntry, notTiff, notFortyTwo, new byte[3]}) {
            assertThat(ExifOrientation.of(TestImages.withExif(JPG, block, false))).isEqualTo(1);
            assertThat(ExifOrientation.of(TestImages.withChunk(PNG, "eXIf", block))).isEqualTo(1);
        }
        byte[] withExif = TestImages.withExif(JPG, tiff(false, 6, "x"), false);
        for (int cut = 3; cut < 40; cut++) {
            assertThat(ExifOrientation.of(Arrays.copyOf(withExif, cut))).isBetween(1, 8);
        }
        byte[] longSegment = withExif.clone();
        longSegment[4] = (byte) 0x7F;                                              // APP1 longer than the file
        assertThat(ExifOrientation.of(longSegment)).isEqualTo(1);
        byte[] hugeChunk = TestImages.withChunk(PNG, "eXIf", tiff(false, 6, "x"));
        ByteBuffer.wrap(hugeChunk).putInt(33, Integer.MAX_VALUE);
        assertThat(ExifOrientation.of(hugeChunk)).isEqualTo(1);
    }

    @Test
    void moreEntriesCountedThanThereAreStopsAtTheBlocksEnd() {
        byte[] manyEntries = tiff(false, 0, "x");
        ByteBuffer.wrap(manyEntries).putShort(8, (short) 0xFFFF);
        assertThat(ExifOrientation.of(TestImages.withExif(JPG, manyEntries, false))).isEqualTo(1);
        byte[] foundFirst = tiff(false, 6, "x");
        ByteBuffer.wrap(foundFirst).putShort(8, (short) 0xFFFF);                   // the tag is within the bytes
        assertThat(ExifOrientation.of(TestImages.withExif(JPG, foundFirst, false))).isEqualTo(6);
    }

    @Test
    void fillBytesBeforeAMarkerAreSkipped() {
        byte[] withExif = TestImages.withExif(JPG, tiff(true, 3, "x"), false);
        byte[] padded = TestImages.concat(Arrays.copyOf(withExif, 2), new byte[] {(byte) 0xFF, (byte) 0xFF},
                Arrays.copyOfRange(withExif, 2, withExif.length));
        assertThat(ExifOrientation.of(padded)).isEqualTo(3);
    }
}
