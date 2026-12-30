package com.sparta.worker.thumbnail;

import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.function.Consumer;
import java.util.zip.CRC32;

import javax.imageio.ImageIO;

/**
 * Sample images made in code (no binary files in the repository): JPGs and PNGs, EXIF blocks with an orientation and
 * a "GPS" text, and forged headers.
 */
final class TestImages {

    /** Stands for the GPS position and camera data a phone writes into EXIF. */
    static final String SECRET = "GPS 51.5074N 0.1278W SECRET-PHONE-SERIAL";

    private TestImages() {
    }

    static BufferedImage image(int width, int height, int type, Consumer<Graphics2D> paint) {
        BufferedImage image = new BufferedImage(width, height, type);
        Graphics2D g = image.createGraphics();
        try {
            paint.accept(g);
        } finally {
            g.dispose();
        }
        return image;
    }

    /** White with a red top-left quarter: shows where the photo's top-left corner ends up. */
    static BufferedImage corner(int width, int height) {
        return image(width, height, BufferedImage.TYPE_INT_RGB, g -> {
            g.setColor(Color.WHITE);
            g.fillRect(0, 0, width, height);
            g.setColor(Color.RED);
            g.fillRect(0, 0, width / 2, height / 2);
        });
    }

    static BufferedImage plain(int width, int height) {
        return image(width, height, BufferedImage.TYPE_INT_RGB, g -> {
            g.setColor(new Color(40, 120, 200));
            g.fillRect(0, 0, width, height);
        });
    }

    static byte[] write(BufferedImage image, String format) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try {
            if (!ImageIO.write(image, format, bytes)) {
                throw new IllegalStateException("no writer for " + format);
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return bytes.toByteArray();
    }

    static byte[] jpg(BufferedImage image) {
        return write(image, "jpeg");
    }

    static byte[] png(BufferedImage image) {
        return write(image, "png");
    }

    /** A TIFF block (the body of EXIF): an ImageDescription holding the text and, above 0, an Orientation. */
    static byte[] tiff(boolean little, int orientation, String text) {
        byte[] ascii = (text + "\0").getBytes(StandardCharsets.US_ASCII);
        int entries = orientation > 0 ? 2 : 1;
        int dataAt = 8 + 2 + entries * 12 + 4;
        ByteBuffer b = ByteBuffer.allocate(dataAt + ascii.length).order(little ? ByteOrder.LITTLE_ENDIAN
                : ByteOrder.BIG_ENDIAN);
        b.put((little ? "II" : "MM").getBytes(StandardCharsets.US_ASCII)).putShort((short) 42).putInt(8);
        b.putShort((short) entries);
        b.putShort((short) 0x010E).putShort((short) 2).putInt(ascii.length).putInt(dataAt);
        if (orientation > 0) {
            b.putShort((short) 0x0112).putShort((short) 3).putInt(1).putShort((short) orientation).putShort((short) 0);
        }
        b.putInt(0);
        b.put(ascii);
        return b.array();
    }

    /** A JPG with an APP1 "Exif" segment right after its start (before the writer's JFIF APP0) or after APP0. */
    static byte[] withExif(byte[] jpg, byte[] tiff, boolean afterApp0) {
        byte[] body = concat("Exif\0\0".getBytes(StandardCharsets.US_ASCII), tiff);
        byte[] segment = concat(new byte[] {(byte) 0xFF, (byte) 0xE1, (byte) ((body.length + 2) >> 8),
            (byte) (body.length + 2)}, body);
        int at = 2;
        if (afterApp0) {
            at = 4 + (((jpg[4] & 0xFF) << 8) | (jpg[5] & 0xFF));
        }
        return concat(Arrays.copyOfRange(jpg, 0, at), segment, Arrays.copyOfRange(jpg, at, jpg.length));
    }

    /** A PNG with a chunk put right after IHDR (8 signature bytes + 25 IHDR bytes). */
    static byte[] withChunk(byte[] png, String type, byte[] data) {
        return insertChunk(png, 33, type, data);
    }

    /** A PNG with a chunk put just before IEND (after the image data). */
    static byte[] withChunkAtEnd(byte[] png, String type, byte[] data) {
        return insertChunk(png, png.length - 12, type, data);
    }

    static byte[] insertChunk(byte[] png, int at, String type, byte[] data) {
        return concat(Arrays.copyOfRange(png, 0, at), chunk(type, data), Arrays.copyOfRange(png, at, png.length));
    }

    static byte[] chunk(String type, byte[] data) {
        byte[] typed = concat(type.getBytes(StandardCharsets.US_ASCII), data);
        CRC32 crc = new CRC32();
        crc.update(typed);
        return concat(ByteBuffer.allocate(4).putInt(data.length).array(), typed,
                ByteBuffer.allocate(4).putInt((int) crc.getValue()).array());
    }

    /** A PNG whose header claims another size (the CRC fixed, so readers trust it): a decompression bomb's header. */
    static byte[] withClaimedSize(byte[] png, int width, int height) {
        byte[] forged = png.clone();
        ByteBuffer.wrap(forged, 16, 8).putInt(width).putInt(height);
        CRC32 crc = new CRC32();
        crc.update(forged, 12, 17);
        ByteBuffer.wrap(forged, 29, 4).putInt((int) crc.getValue());
        return forged;
    }

    static byte[] concat(byte[]... parts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] part : parts) {
            out.writeBytes(part);
        }
        return out.toByteArray();
    }

    static boolean contains(byte[] haystack, byte[] needle) {
        outer:
        for (int i = 0; i + needle.length <= haystack.length; i++) {
            for (int j = 0; j < needle.length; j++) {
                if (haystack[i + j] != needle[j]) {
                    continue outer;
                }
            }
            return true;
        }
        return false;
    }
}
