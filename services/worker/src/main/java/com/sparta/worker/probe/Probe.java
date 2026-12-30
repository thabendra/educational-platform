package com.sparta.worker.probe;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import com.sparta.contracts.events.ProcessingResult.Reason;
import com.sparta.worker.WorkerProperties;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Reads the real file and refuses one that can't be published, whatever the browser said (WRK-02, FR-PR-04). The
 * rules run in this order; the first that fails is the reason (main flow 2):
 *
 * <pre>
 * NOT_MP4                  the mov/mp4 family and an MP4 brand: a .mov (brand "qt  ") is refused (NFR-SE-07, D85)
 * NO_VIDEO                 a picture stream (a cover picture is not one)
 * NO_AUDIO                 a sound stream; with several, the first is used
 * NOT_LANDSCAPE            the displayed width above the height, after the rotation (D86); square is refused
 * RESOLUTION_NOT_ACCEPTED  the displayed height is one of worker.ladder.heights (BR-PR-02)
 * </pre>
 *
 * A file FFprobe can't read, or one without a length or a frame rate, is NOT_MP4 (D87). A rejection is a known result,
 * not an error: it is never retried (§5.2).
 */
@Component
public class Probe {

    private static final Logger log = LoggerFactory.getLogger(Probe.class);
    /** ISO base media and MP4 brands (ISO/IEC 14496-12 and -14); QuickTime's "qt  " is not one. */
    static final Set<String> MP4_BRANDS = Set.of("isom", "iso2", "iso3", "iso4", "iso5", "iso6", "iso7", "iso8",
            "iso9", "mp41", "mp42", "avc1", "dash");
    private static final JsonMapper JSON = JsonMapper.builder().build();

    /** What a probe found: the facts for the encoder, or the reason the file is refused. */
    public sealed interface Verdict permits Accepted, Rejected {
    }

    public record Accepted(ProbeResult facts) implements Verdict {
    }

    public record Rejected(Reason reason) implements Verdict {
    }

    private final Ffprobe ffprobe;
    private final Set<Integer> heights;

    @Autowired
    public Probe(Ffprobe ffprobe, WorkerProperties settings) {
        this(ffprobe, settings.ladder().heights());
    }

    Probe(Ffprobe ffprobe, List<Integer> heights) {
        this.ffprobe = ffprobe;
        this.heights = Set.copyOf(heights);
    }

    /** Probes the job's raw file (in its temp folder) and applies the rules. */
    public Verdict check(Path source) throws IOException, InterruptedException {
        JsonNode probed;
        try {
            probed = JSON.readTree(ffprobe.read(source));
        } catch (Ffprobe.Unreadable e) {
            return unreadable(e.getMessage());
        } catch (JacksonException e) {
            return unreadable("the output is not JSON");
        }
        return judge(probed);
    }

    Verdict judge(JsonNode probed) {
        JsonNode format = probed.path("format");
        if (!isMp4(format)) {
            return new Rejected(Reason.NOT_MP4);
        }
        JsonNode video = first(probed, "video");
        if (video == null) {
            return new Rejected(Reason.NO_VIDEO);
        }
        JsonNode audio = first(probed, "audio");
        if (audio == null) {
            return new Rejected(Reason.NO_AUDIO);
        }
        int storedWidth = video.path("width").asInt(0);
        int storedHeight = video.path("height").asInt(0);
        if (storedWidth <= 0 || storedHeight <= 0) {
            return unreadable("the picture has no size");
        }
        int rotation = rotation(video);
        boolean turned = rotation == 90 || rotation == 270;
        int width = turned ? storedHeight : storedWidth;
        int height = turned ? storedWidth : storedHeight;
        if (width <= height) {
            return new Rejected(Reason.NOT_LANDSCAPE);
        }
        if (!heights.contains(height)) {
            return new Rejected(Reason.RESOLUTION_NOT_ACCEPTED);
        }
        double duration = number(format.path("duration"));
        if (!(duration > 0)) {
            duration = number(video.path("duration"));
        }
        if (!(duration > 0)) {
            return unreadable("no length");
        }
        long fps = Math.round(rate(video.path("avg_frame_rate")));
        if (fps <= 0) {
            fps = Math.round(rate(video.path("r_frame_rate")));
        }
        if (fps <= 0) {
            return unreadable("no frame rate");
        }
        return new Accepted(new ProbeResult(width, height, rotation, (int) fps, duration,
                text(video.path("codec_name")), text(audio.path("codec_name"))));
    }

    private static Rejected unreadable(String why) {
        log.atInfo().addKeyValue("event", "probe.unreadable").addKeyValue("why", why)
                .log("probe.unreadable: the file is refused as NOT_MP4");
        return new Rejected(Reason.NOT_MP4);
    }

    /** FFprobe names the whole family "mov,mp4,m4a,3gp,3g2,mj2", so the brand tells MP4 from QuickTime (D85). */
    private static boolean isMp4(JsonNode format) {
        String name = text(format.path("format_name"));
        if (name == null || !List.of(name.split(",")).contains("mp4")) {
            return false;
        }
        JsonNode tags = format.path("tags");
        List<String> brands = new ArrayList<>();
        String major = text(tags.path("major_brand"));
        if (major != null) {
            brands.add(major);
        }
        String compatible = text(tags.path("compatible_brands"));
        for (int at = 0; compatible != null && at + 4 <= compatible.length(); at += 4) {
            brands.add(compatible.substring(at, at + 4));
        }
        return brands.stream().anyMatch(MP4_BRANDS::contains);
    }

    /** The first stream of the type; a cover picture (attached_pic) is not the video. */
    private static JsonNode first(JsonNode probed, String type) {
        for (JsonNode stream : probed.path("streams")) {
            if (type.equals(text(stream.path("codec_type")))
                    && stream.path("disposition").path("attached_pic").asInt(0) != 1) {
                return stream;
            }
        }
        return null;
    }

    /**
     * The rotation in degrees, 0 to 270: the display matrix of a newer FFprobe, else the old rotate tag (D86). A phone
     * video stored 1920×1080 with -90 or 90 plays as portrait.
     */
    private static int rotation(JsonNode video) {
        double degrees = 0;
        boolean found = false;
        for (JsonNode side : video.path("side_data_list")) {
            if ("Display Matrix".equals(text(side.path("side_data_type")))) {
                degrees = number(side.path("rotation"));
                found = true;
                break;
            }
        }
        if (!found) {
            degrees = number(video.path("tags").path("rotate"));
        }
        if (Double.isNaN(degrees)) {
            return 0;
        }
        long quarter = Math.round(degrees / 90);
        return (int) Math.floorMod(quarter * 90, 360L);
    }

    /** A rate such as "30000/1001"; 0 when unknown ("0/0"). */
    private static double rate(JsonNode node) {
        String value = text(node);
        if (value == null) {
            return 0;
        }
        String[] parts = value.split("/");
        double numerator = parse(parts[0]);
        double denominator = parts.length == 2 ? parse(parts[1]) : 1;
        double rate = numerator / denominator;
        return Double.isFinite(rate) ? rate : 0;
    }

    /** FFprobe writes most numbers as text ("12.345"); NaN when absent or not a number. */
    private static double number(JsonNode node) {
        if (node.isNumber()) {
            return node.doubleValue();
        }
        String value = text(node);
        return value == null ? Double.NaN : parse(value);
    }

    private static double parse(String value) {
        try {
            return Double.parseDouble(value.trim());
        } catch (NumberFormatException e) {
            return Double.NaN;
        }
    }

    private static String text(JsonNode node) {
        return node.isString() ? node.stringValue() : null;
    }
}
