package com.sparta.worker.thumbnail;

import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.Iterator;

import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageReadParam;
import javax.imageio.ImageReader;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.stream.ImageInputStream;
import javax.imageio.stream.ImageOutputStream;
import javax.imageio.stream.MemoryCacheImageInputStream;
import javax.imageio.stream.MemoryCacheImageOutputStream;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import com.sparta.worker.WorkerProperties;

/**
 * Turns the vendor's uploaded thumbnail into the one standard card image (WRK-04, BR-UP-03, CR-14), with Java's
 * ImageIO (D89):
 *
 * <pre>
 * the first bytes say JPG (FF D8 FF) or PNG (89 'PNG' 0D 0A 1A 0A), whatever the key's name (D91)  else Invalid
 * the size from the header only: a side above 10,000 px is an image bomb                         else Invalid
 * decoded at the smallest resolution that is still twice the result (less memory)                 else Invalid
 * made upright from the EXIF orientation (D92), flattened on white (PNG transparency)
 * scaled to fit worker.thumbnail.width × width·9/16, keeping its shape, never scaled up
 * written as JPG of worker.thumbnail.jpeg-quality with no metadata: EXIF, GPS and comments are not copied
 * </pre>
 *
 * Re-encoding keeps nothing but the pixels, so nothing hidden in the upload reaches a customer. Image data stays in
 * memory (no ImageIO disk cache): the upload is at most 2 MB and the pixels are bounded by the size check.
 */
@Component
public class ThumbnailImage {

    /** Larger sides are refused before decoding (decompression bombs). */
    static final int MAX_SIDE = 10_000;
    private static final byte[] JPEG = {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF};
    private static final byte[] PNG = {(byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A};

    /** The upload is not a usable JPG or PNG: the job is rejected with THUMBNAIL_INVALID. */
    public static final class Invalid extends Exception {

        Invalid(String why) {
            super(why);
        }
    }

    private final int boxWidth;
    private final int boxHeight;
    private final float quality;

    @Autowired
    public ThumbnailImage(WorkerProperties settings) {
        this(settings.thumbnail().width(), settings.thumbnail().height(), settings.thumbnail().jpegQuality());
    }

    ThumbnailImage(int boxWidth, int boxHeight, int jpegQuality) {
        this.boxWidth = boxWidth;
        this.boxHeight = boxHeight;
        this.quality = jpegQuality / 100f;
    }

    /** The card image's JPG bytes. */
    public byte[] make(byte[] upload) throws Invalid {
        String format = format(upload);
        int orientation = ExifOrientation.of(upload);
        boolean turned = orientation >= 5;              // 5 to 8 swap width and height: fit the stored image sideways
        int boxW = turned ? boxHeight : boxWidth;
        int boxH = turned ? boxWidth : boxHeight;
        Decoded decoded = decode(upload, format, boxW, boxH);
        return encode(upright(fit(flatten(decoded.image()), decoded.width(), decoded.height()), orientation));
    }

    private static String format(byte[] upload) throws Invalid {
        if (startsWith(upload, JPEG)) {
            return "jpeg";
        }
        if (startsWith(upload, PNG)) {
            return "png";
        }
        throw new Invalid("not a JPG or PNG");
    }

    /** The decoded (maybe subsampled) pixels and the result's size, from the original size so rounding is exact. */
    private record Decoded(BufferedImage image, int width, int height) {
    }

    /** Reads the header's size first; decodes only an image within MAX_SIDE, subsampled towards the box. */
    private static Decoded decode(byte[] upload, String format, int boxW, int boxH) throws Invalid {
        Iterator<ImageReader> readers = ImageIO.getImageReadersByFormatName(format);
        if (!readers.hasNext()) {
            throw new Invalid("no " + format + " reader");
        }
        ImageReader reader = readers.next();
        try (ImageInputStream input = new MemoryCacheImageInputStream(new ByteArrayInputStream(upload))) {
            reader.setInput(input, true, true);
            int width = reader.getWidth(0);
            int height = reader.getHeight(0);
            if (width < 1 || height < 1 || width > MAX_SIDE || height > MAX_SIDE) {
                throw new Invalid("size " + width + "×" + height + " is outside 1 to " + MAX_SIDE + " px");
            }
            int[] size = fitted(width, height, boxW, boxH);
            int step = Math.max(1, Math.min(width / (2 * size[0]), height / (2 * size[1])));
            ImageReadParam param = reader.getDefaultReadParam();
            param.setSourceSubsampling(step, step, 0, 0);
            return new Decoded(reader.read(0, param), size[0], size[1]);
        } catch (IOException | RuntimeException e) {
            throw new Invalid("can't be decoded: " + e.getClass().getSimpleName());
        } finally {
            reader.dispose();
        }
    }

    /** Opaque RGB on white: transparent pixels become white, grey and palette images become RGB. */
    private static BufferedImage flatten(BufferedImage image) {
        BufferedImage flat = new BufferedImage(image.getWidth(), image.getHeight(), BufferedImage.TYPE_INT_RGB);
        Graphics2D g = flat.createGraphics();
        try {
            g.setColor(Color.WHITE);
            g.fillRect(0, 0, flat.getWidth(), flat.getHeight());
            g.drawImage(image, 0, 0, null);
        } finally {
            g.dispose();
        }
        return flat;
    }

    /** Halves while that stays above the result (a smooth result from a large image), then one last bicubic step. */
    private static BufferedImage fit(BufferedImage image, int width, int height) {
        BufferedImage current = image;
        while (current.getWidth() / 2 >= width && current.getHeight() / 2 >= height) {
            current = resize(current, current.getWidth() / 2, current.getHeight() / 2);
        }
        if (current.getWidth() != width || current.getHeight() != height) {
            current = resize(current, width, height);
        }
        return current;
    }

    /** The size within the box, keeping the shape, never larger than the image (no upscaling). */
    static int[] fitted(int width, int height, int boxW, int boxH) {
        double scale = Math.min(1.0, Math.min((double) boxW / width, (double) boxH / height));
        return new int[] {Math.max(1, (int) Math.round(width * scale)), Math.max(1, (int) Math.round(height * scale))};
    }

    private static BufferedImage resize(BufferedImage image, int width, int height) {
        BufferedImage resized = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = resized.createGraphics();
        try {
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
            g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
            g.drawImage(image, 0, 0, width, height, null);
        } finally {
            g.dispose();
        }
        return resized;
    }

    /** Applies the EXIF orientation, so the card shows the photo as the phone (and the browser preview) shows it. */
    static BufferedImage upright(BufferedImage image, int orientation) {
        if (orientation <= ExifOrientation.AS_STORED || orientation > 8) {
            return image;
        }
        int w = image.getWidth();
        int h = image.getHeight();
        boolean turned = orientation >= 5;
        BufferedImage out = new BufferedImage(turned ? h : w, turned ? w : h, BufferedImage.TYPE_INT_RGB);
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int rgb = image.getRGB(x, y);
                switch (orientation) {
                    case 2 -> out.setRGB(w - 1 - x, y, rgb);
                    case 3 -> out.setRGB(w - 1 - x, h - 1 - y, rgb);
                    case 4 -> out.setRGB(x, h - 1 - y, rgb);
                    case 5 -> out.setRGB(y, x, rgb);
                    case 6 -> out.setRGB(h - 1 - y, x, rgb);
                    case 7 -> out.setRGB(h - 1 - y, w - 1 - x, rgb);
                    default -> out.setRGB(y, w - 1 - x, rgb);  // 8
                }
            }
        }
        return out;
    }

    /** JPG of the quality, with no metadata passed in: the writer adds only its plain JFIF header. */
    private byte[] encode(BufferedImage image) {
        ImageWriter writer = ImageIO.getImageWritersByFormatName("jpeg").next();
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ImageOutputStream output = new MemoryCacheImageOutputStream(bytes)) {
            writer.setOutput(output);
            ImageWriteParam param = writer.getDefaultWriteParam();
            param.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
            param.setCompressionQuality(quality);
            writer.write(null, new IIOImage(image, null, null), param);
        } catch (IOException e) {
            throw new UncheckedIOException(e);          // in memory: not the upload's fault, the try fails
        } finally {
            writer.dispose();
        }
        return bytes.toByteArray();
    }

    private static boolean startsWith(byte[] upload, byte[] magic) {
        if (upload.length < magic.length) {
            return false;
        }
        for (int i = 0; i < magic.length; i++) {
            if (upload[i] != magic[i]) {
                return false;
            }
        }
        return true;
    }
}
