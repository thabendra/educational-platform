package com.sparta.worker.thumbnail;

import java.nio.charset.StandardCharsets;

/**
 * Reads the one EXIF value the card image needs before all metadata is dropped: the Orientation tag (0x0112) that a
 * phone writes when it stores a photo sideways (D92). Only that tag is read, from a JPEG's APP1 "Exif" segment or a
 * PNG's eXIf chunk; every offset is checked against the file, so a broken or hostile block gives 1 (as stored).
 *
 * <pre>
 * 1 as stored   2 mirrored         3 turned 180°     4 mirrored upside down
 * 5 transposed  6 turned 90° right 7 transversed     8 turned 90° left
 * </pre>
 */
final class ExifOrientation {

    static final int AS_STORED = 1;
    private static final int ORIENTATION_TAG = 0x0112;
    private static final int SHORT_TYPE = 3;
    private static final byte[] EXIF_HEADER = "Exif\0\0".getBytes(StandardCharsets.US_ASCII);

    private ExifOrientation() {
    }

    /** The orientation of a JPG or PNG file, 1 to 8; 1 when it has none or it can't be read. */
    static int of(byte[] file) {
        if (file.length > 2 && (file[0] & 0xFF) == 0xFF && (file[1] & 0xFF) == 0xD8) {
            return ofJpeg(file);
        }
        if (file.length > 8 && (file[0] & 0xFF) == 0x89 && file[1] == 'P' && file[2] == 'N' && file[3] == 'G') {
            return ofPng(file);
        }
        return AS_STORED;
    }

    /** Walks the segments up to the image data (SOS); the EXIF block is an APP1 starting with "Exif\0\0". */
    private static int ofJpeg(byte[] file) {
        int at = 2;
        while (at + 4 <= file.length) {
            if ((file[at] & 0xFF) != 0xFF) {
                return AS_STORED;
            }
            int marker = file[at + 1] & 0xFF;
            if (marker == 0xFF) {                       // fill byte
                at++;
                continue;
            }
            if (marker == 0xDA || marker == 0xD9) {     // the image data or the end: no EXIF before it
                return AS_STORED;
            }
            if (marker == 0x01 || (marker >= 0xD0 && marker <= 0xD7)) {
                at += 2;
                continue;
            }
            int length = u16(file, at + 2, false);
            int end = at + 2 + length;
            if (length < 2 || end > file.length) {
                return AS_STORED;
            }
            if (marker == 0xE1 && startsWith(file, at + 4, end, EXIF_HEADER)) {
                return ofTiff(file, at + 4 + EXIF_HEADER.length, end);
            }
            at = end;
        }
        return AS_STORED;
    }

    /** Walks the chunks up to the image data (IDAT); eXIf holds the TIFF block itself. */
    private static int ofPng(byte[] file) {
        int at = 8;
        while (at + 8 <= file.length) {
            long length = u32(file, at, false);
            String type = new String(file, at + 4, 4, StandardCharsets.US_ASCII);
            long end = at + 8 + length;
            if (end + 4 > file.length || "IDAT".equals(type) || "IEND".equals(type)) {
                return AS_STORED;
            }
            if ("eXIf".equals(type)) {
                return ofTiff(file, at + 8, (int) end);
            }
            at = (int) end + 4;                         // the chunk's CRC
        }
        return AS_STORED;
    }

    /** A TIFF header ("II" or "MM", 42) and the first IFD's entries, all within [start, end). */
    private static int ofTiff(byte[] file, int start, int end) {
        if (start + 8 > end) {
            return AS_STORED;
        }
        boolean little;
        if (file[start] == 'I' && file[start + 1] == 'I') {
            little = true;
        } else if (file[start] == 'M' && file[start + 1] == 'M') {
            little = false;
        } else {
            return AS_STORED;
        }
        if (u16(file, start + 2, little) != 42) {
            return AS_STORED;
        }
        long ifd = start + u32(file, start + 4, little);
        if (ifd + 2 > end) {
            return AS_STORED;
        }
        int entries = u16(file, (int) ifd, little);
        for (int i = 0; i < entries; i++) {
            long entry = ifd + 2 + 12L * i;
            if (entry + 12 > end) {
                return AS_STORED;
            }
            int at = (int) entry;
            if (u16(file, at, little) == ORIENTATION_TAG) {
                int value = u16(file, at + 8, little);
                boolean valid = u16(file, at + 2, little) == SHORT_TYPE && value >= 1 && value <= 8;
                return valid ? value : AS_STORED;
            }
        }
        return AS_STORED;
    }

    private static boolean startsWith(byte[] file, int at, int end, byte[] prefix) {
        if (at + prefix.length > end) {
            return false;
        }
        for (int i = 0; i < prefix.length; i++) {
            if (file[at + i] != prefix[i]) {
                return false;
            }
        }
        return true;
    }

    private static int u16(byte[] file, int at, boolean little) {
        int a = file[at] & 0xFF;
        int b = file[at + 1] & 0xFF;
        return little ? a | b << 8 : a << 8 | b;
    }

    private static long u32(byte[] file, int at, boolean little) {
        long high = u16(file, at + (little ? 2 : 0), little);
        long low = u16(file, at + (little ? 0 : 2), little);
        return high << 16 | low;
    }
}
