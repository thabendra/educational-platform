package com.sparta.worker.encode;

import java.util.List;
import java.util.Locale;

import com.sparta.worker.encode.Ladder.Rendition;

/**
 * The two manifests of one video (WRK-03, D120, NFR-CO-05): the HLS master playlist for Safari and the DASH manifest
 * for other browsers. Each FFmpeg run knows only its own rendition, so the whole ladder's manifests are written here.
 * Both list the same files (§8.13, no second copy):
 *
 * <pre>
 * streams/{videoId}/v1080/init.mp4  seg_00001.m4s …  index.m3u8      one folder per rendition (Ladder)
 * streams/{videoId}/audio/init.mp4  seg_00001.m4s …  index.m3u8      the one audio rendition (D-14)
 * streams/{videoId}/master.m3u8     HLS version 7: one variant per height, all with the audio group
 * streams/{videoId}/manifest.mpd    DASH: one video AdaptationSet (a Representation per height), one audio
 * </pre>
 *
 * Every path in them is relative to the manifest, so the CDN path or a local folder works the same.
 */
public final class Manifests {

    public static final String AUDIO = "audio";
    public static final String INDEX = "index.m3u8";
    public static final String INIT = "init.mp4";
    /** FFmpeg's segment name template ($Number%05d$ in the DASH muxer's and the MPD's spelling). */
    public static final String SEGMENT_TEMPLATE = "seg_$Number%05d$.m4s";
    /** AAC-LC (RFC 6381). */
    public static final String AUDIO_CODECS = "mp4a.40.2";
    /** The audio rendition's sample rate and channels (FFmpeg is told so). */
    public static final int AUDIO_SAMPLE_RATE = 48_000;
    public static final int AUDIO_CHANNELS = 2;

    private Manifests() {
    }

    /**
     * master.m3u8. BANDWIDTH is the variant's peak (maxrate plus the audio), AVERAGE-BANDWIDTH its target; both in
     * bits a second.
     */
    public static String master(List<Rendition> renditions, int audioKbps) {
        StringBuilder m3u8 = new StringBuilder()
                .append("#EXTM3U\n")
                .append("#EXT-X-VERSION:7\n")
                .append("#EXT-X-INDEPENDENT-SEGMENTS\n")
                .append("#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"").append(AUDIO).append("\",NAME=\"").append(AUDIO)
                .append("\",DEFAULT=YES,AUTOSELECT=YES,CHANNELS=\"").append(AUDIO_CHANNELS).append("\",URI=\"")
                .append(AUDIO).append('/').append(INDEX).append("\"\n");
        for (Rendition rendition : renditions) {
            m3u8.append("#EXT-X-STREAM-INF:BANDWIDTH=").append(bits(rendition.maxrateKbps() + audioKbps))
                    .append(",AVERAGE-BANDWIDTH=").append(bits(rendition.videoKbps() + audioKbps))
                    .append(",RESOLUTION=").append(rendition.width()).append('x').append(rendition.height())
                    .append(",FRAME-RATE=").append(String.format(Locale.ROOT, "%.3f", (double) rendition.fps()))
                    .append(",CODECS=\"").append(rendition.codecs()).append(',').append(AUDIO_CODECS)
                    .append("\",AUDIO=\"").append(AUDIO).append("\"\n")
                    .append(rendition.folder()).append('/').append(INDEX).append('\n');
        }
        return m3u8.toString();
    }

    /**
     * manifest.mpd: static (on demand), the isoff-live profile's numbered segments, one SegmentTemplate per
     * Representation with the segment length; the segments start at 1, as FFmpeg numbers them.
     */
    public static String mpd(List<Rendition> renditions, int audioKbps, double durationSec, int segmentSec) {
        Rendition top = renditions.getFirst();
        String duration = String.format(Locale.ROOT, "PT%.3fS", durationSec);
        StringBuilder mpd = new StringBuilder()
                .append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
                .append("<MPD xmlns=\"urn:mpeg:dash:schema:mpd:2011\" ")
                .append("profiles=\"urn:mpeg:dash:profile:isoff-live:2011\" type=\"static\" ")
                .append("mediaPresentationDuration=\"").append(duration).append("\" ")
                .append("minBufferTime=\"PT").append(segmentSec).append("S\">\n")
                .append("  <Period id=\"0\" start=\"PT0S\">\n")
                .append("    <AdaptationSet id=\"0\" contentType=\"video\" mimeType=\"video/mp4\" ")
                .append("segmentAlignment=\"true\" startWithSAP=\"1\" maxWidth=\"").append(top.width())
                .append("\" maxHeight=\"").append(top.height()).append("\">\n");
        for (Rendition rendition : renditions) {
            mpd.append("      <Representation id=\"").append(rendition.folder()).append("\" bandwidth=\"")
                    .append(bits(rendition.maxrateKbps())).append("\" width=\"").append(rendition.width())
                    .append("\" height=\"").append(rendition.height()).append("\" frameRate=\"")
                    .append(rendition.fps()).append("\" sar=\"1:1\" codecs=\"").append(rendition.codecs())
                    .append("\">\n")
                    .append(template(rendition.folder(), segmentSec))
                    .append("      </Representation>\n");
        }
        return mpd.append("    </AdaptationSet>\n")
                .append("    <AdaptationSet id=\"1\" contentType=\"audio\" mimeType=\"audio/mp4\" ")
                .append("segmentAlignment=\"true\" startWithSAP=\"1\">\n")
                .append("      <Representation id=\"").append(AUDIO).append("\" bandwidth=\"").append(bits(audioKbps))
                .append("\" codecs=\"").append(AUDIO_CODECS).append("\" audioSamplingRate=\"")
                .append(AUDIO_SAMPLE_RATE).append("\">\n")
                .append("        <AudioChannelConfiguration ")
                .append("schemeIdUri=\"urn:mpeg:dash:23003:3:audio_channel_configuration:2011\" value=\"")
                .append(AUDIO_CHANNELS).append("\"/>\n")
                .append(template(AUDIO, segmentSec))
                .append("      </Representation>\n")
                .append("    </AdaptationSet>\n")
                .append("  </Period>\n")
                .append("</MPD>\n")
                .toString();
    }

    private static String template(String folder, int segmentSec) {
        return "        <SegmentTemplate timescale=\"1000\" duration=\"" + segmentSec * 1000
                + "\" startNumber=\"1\" initialization=\"" + folder + "/" + INIT + "\" media=\"" + folder + "/"
                + SEGMENT_TEMPLATE + "\"/>\n";
    }

    private static long bits(int kbps) {
        return kbps * 1000L;
    }
}
