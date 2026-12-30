package com.sparta.worker.thumbnail;

import static com.sparta.worker.thumbnail.TestImages.SECRET;
import static com.sparta.worker.thumbnail.TestImages.contains;
import static com.sparta.worker.thumbnail.TestImages.corner;
import static com.sparta.worker.thumbnail.TestImages.jpg;
import static com.sparta.worker.thumbnail.TestImages.plain;
import static com.sparta.worker.thumbnail.TestImages.png;
import static com.sparta.worker.thumbnail.TestImages.tiff;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Random;

import javax.imageio.ImageIO;

import org.junit.jupiter.api.Test;

/**
 * The standard card image (WRK-04): scaling within 1280 × 720 without upscaling, no metadata left (AC-1), transparency
 * on white, the EXIF orientation applied (D92), and the uploads refused as THUMBNAIL_INVALID (AC-2).
 */
class ThumbnailImageTest {

    final ThumbnailImage thumbnails = new ThumbnailImage(1280, 720, 85);

    static BufferedImage read(byte[] jpg) throws IOException {
        assertThat(jpg).startsWith(0xFF, 0xD8, 0xFF);
        BufferedImage image = ImageIO.read(new ByteArrayInputStream(jpg));
        assertThat(image).isNotNull();
        return image;
    }

    static void assertNoMetadata(byte[] jpg) {
        assertThat(contains(jpg, SECRET.getBytes(StandardCharsets.US_ASCII))).as("the hidden text").isFalse();
        assertThat(contains(jpg, "Exif".getBytes(StandardCharsets.US_ASCII))).as("an EXIF block").isFalse();
        assertThat(contains(jpg, new byte[] {(byte) 0xFF, (byte) 0xE1})).as("an APP1 segment").isFalse();
    }

    static void assertSize(BufferedImage image, int width, int height) {
        assertThat(image.getWidth()).isEqualTo(width);
        assertThat(image.getHeight()).isEqualTo(height);
    }

    @Test
    void ac1APngOf3000By2000WithGpsExifBecomesA1080By720JpgWithoutMetadata() throws Exception {
        byte[] upload = TestImages.withChunk(png(plain(3000, 2000)), "eXIf", tiff(false, 1, SECRET));
        upload = TestImages.withChunk(upload, "tEXt", ("Comment\0" + SECRET).getBytes(StandardCharsets.US_ASCII));

        byte[] made = thumbnails.make(upload);

        assertSize(read(made), 1080, 720);
        assertNoMetadata(made);
    }

    @Test
    void aJpgsExifIsDroppedWhereverItSits() throws Exception {
        for (boolean afterApp0 : new boolean[] {false, true}) {
            byte[] upload = TestImages.withExif(jpg(plain(1600, 900)), tiff(true, 1, SECRET), afterApp0);
            byte[] made = thumbnails.make(upload);
            assertSize(read(made), 1280, 720);
            assertNoMetadata(made);
        }
    }

    @Test
    void theImageFitsTheBoxKeepingItsShapeAndIsNeverScaledUp() throws Exception {
        assertSize(read(thumbnails.make(png(plain(400, 300)))), 400, 300);
        assertSize(read(thumbnails.make(png(plain(1000, 2000)))), 360, 720);
        assertSize(read(thumbnails.make(png(plain(4000, 1000)))), 1280, 320);
        assertSize(read(thumbnails.make(jpg(plain(1280, 720)))), 1280, 720);
        assertSize(read(thumbnails.make(jpg(plain(1920, 1080)))), 1280, 720);
        assertThat(ThumbnailImage.fitted(1, 10_000, 1280, 720)).containsExactly(1, 720);
    }

    @Test
    void aSmallerBoxFromTheSettingsIsUsed() throws Exception {
        assertSize(read(new ThumbnailImage(640, 360, 85).make(png(plain(3000, 2000)))), 540, 360);
    }

    @Test
    void transparencyIsFlattenedOnWhite() throws Exception {
        BufferedImage clear = TestImages.image(200, 100, BufferedImage.TYPE_INT_ARGB, g -> {
            g.setColor(new Color(255, 0, 0, 0));
            g.fillRect(0, 0, 200, 100);
        });
        Color pixel = new Color(read(thumbnails.make(png(clear))).getRGB(100, 50));
        assertThat(pixel.getRed()).isGreaterThan(245);
        assertThat(pixel.getGreen()).isGreaterThan(245);
        assertThat(pixel.getBlue()).isGreaterThan(245);
    }

    @Test
    void greyAndPaletteImagesAreMadeColourJpgs() throws Exception {
        BufferedImage grey = TestImages.image(300, 200, BufferedImage.TYPE_BYTE_GRAY, g -> g.fillRect(0, 0, 150, 200));
        BufferedImage palette = TestImages.image(300, 200, BufferedImage.TYPE_BYTE_INDEXED,
                g -> g.fillRect(0, 0, 150, 200));
        assertSize(read(thumbnails.make(png(grey))), 300, 200);
        assertSize(read(thumbnails.make(png(palette))), 300, 200);
    }

    /** Where the stored photo's top-left (red) corner shows, for each EXIF orientation. */
    @Test
    void everyExifOrientationShowsThePhotoUpright() throws Exception {
        String[] expected = {"top-left", "top-right", "bottom-right", "bottom-left", "top-left", "top-right",
            "bottom-right", "bottom-left"};
        for (int orientation = 1; orientation <= 8; orientation++) {
            byte[] upload = TestImages.withExif(jpg(corner(160, 80)), tiff(false, orientation, "x"), true);
            BufferedImage made = read(thumbnails.make(upload));
            boolean turned = orientation >= 5;
            assertSize(made, turned ? 80 : 160, turned ? 160 : 80);
            assertThat(redCorner(made)).as("orientation " + orientation).isEqualTo(expected[orientation - 1]);
        }
    }

    @Test
    void aPngsExifOrientationIsAppliedToo() throws Exception {
        byte[] upload = TestImages.withChunk(png(corner(160, 80)), "eXIf", tiff(true, 6, "x"));
        BufferedImage made = read(thumbnails.make(upload));
        assertSize(made, 80, 160);
        assertThat(redCorner(made)).isEqualTo("top-right");
    }

    @Test
    void aSidewaysPhoneShotIsFittedAsItIsShown() throws Exception {
        byte[] upload = TestImages.withExif(jpg(plain(4000, 3000)), tiff(true, 6, SECRET), false);
        byte[] made = thumbnails.make(upload);
        assertSize(read(made), 540, 720);                              // shown 3000 × 4000
        assertNoMetadata(made);
    }

    static String redCorner(BufferedImage image) {
        int w = image.getWidth();
        int h = image.getHeight();
        String found = null;
        int[][] points = {{w / 4, h / 4}, {3 * w / 4, h / 4}, {3 * w / 4, 3 * h / 4}, {w / 4, 3 * h / 4}};
        String[] names = {"top-left", "top-right", "bottom-right", "bottom-left"};
        for (int i = 0; i < points.length; i++) {
            Color pixel = new Color(image.getRGB(points[i][0], points[i][1]));
            if (pixel.getRed() > 200 && pixel.getGreen() < 80 && pixel.getBlue() < 80) {
                assertThat(found).as("one red corner only").isNull();
                found = names[i];
            }
        }
        return found;
    }

    @Test
    void ac2FilesThatAreNotJpgOrPngAreInvalid() {
        byte[] exe = TestImages.concat("MZ".getBytes(StandardCharsets.US_ASCII), new byte[510]);
        byte[] gif = "GIF89a....".getBytes(StandardCharsets.US_ASCII);
        for (byte[] upload : new byte[][] {exe, gif, new byte[0], {(byte) 0xFF, (byte) 0xD8}}) {
            assertThatThrownBy(() -> thumbnails.make(upload)).isInstanceOf(ThumbnailImage.Invalid.class)
                    .hasMessage("not a JPG or PNG");
        }
    }

    @Test
    void ac2AnImageWiderOrTallerThan10000PixelsIsInvalidBeforeDecoding() {
        assertThatThrownBy(() -> thumbnails.make(png(plain(20_000, 1)))).isInstanceOf(ThumbnailImage.Invalid.class)
                .hasMessageContaining("20000×1");
        assertThatThrownBy(() -> thumbnails.make(png(plain(1, 10_001)))).isInstanceOf(ThumbnailImage.Invalid.class);
        byte[] bomb = TestImages.withClaimedSize(png(plain(1, 1)), 50_000, 50_000);
        assertThatThrownBy(() -> thumbnails.make(bomb)).isInstanceOf(ThumbnailImage.Invalid.class)
                .hasMessageContaining("50000×50000");
    }

    @Test
    void theLargestAllowedSideIsKept() throws Exception {
        assertSize(read(thumbnails.make(png(plain(10_000, 10)))), 1280, 1);
    }

    @Test
    void aFileThatOnlyStartsLikeAnImageIsInvalid() {
        byte[] fakeJpg = TestImages.concat(new byte[] {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF}, new byte[64]);
        byte[] png = png(plain(300, 200));
        byte[] cutPng = Arrays.copyOf(png, 40);
        byte[] cutJpg = Arrays.copyOf(jpg(plain(300, 200)), 300);
        for (byte[] upload : new byte[][] {fakeJpg, cutPng, cutJpg}) {
            assertThatThrownBy(() -> thumbnails.make(upload)).isInstanceOf(ThumbnailImage.Invalid.class)
                    .hasMessageStartingWith("can't be decoded");
        }
    }

    @Test
    void theQualitySettingIsUsed() throws Exception {
        Random random = new Random(3);
        BufferedImage noise = new BufferedImage(600, 400, BufferedImage.TYPE_INT_RGB);
        for (int y = 0; y < 400; y++) {
            for (int x = 0; x < 600; x++) {
                noise.setRGB(x, y, random.nextInt(0xFFFFFF));
            }
        }
        byte[] upload = png(noise);
        assertThat(new ThumbnailImage(1280, 720, 30).make(upload).length)
                .isLessThan(new ThumbnailImage(1280, 720, 95).make(upload).length);
    }
}
