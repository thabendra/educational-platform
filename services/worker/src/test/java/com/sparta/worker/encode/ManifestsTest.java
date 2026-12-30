package com.sparta.worker.encode;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

import javax.xml.parsers.DocumentBuilderFactory;

import org.junit.jupiter.api.Test;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

import com.sparta.worker.WorkerProperties;
import com.sparta.worker.encode.Ladder.Rendition;
import com.sparta.worker.probe.ProbeResult;

/**
 * The manifest writer (WRK-03, D120, NFR-CO-05): master.m3u8 and manifest.mpd for the whole ladder, both pointing at
 * the same files.
 */
class ManifestsTest {

    static final List<Rendition> FULL = Ladder.of(new ProbeResult(1920, 1080, 0, 30, 12.5, "h264", "aac"),
            new WorkerProperties.Ladder(List.of(1080, 720, 480, 360, 240), List.of(5000, 2800, 1400, 800, 400)),
            new WorkerProperties.Cmaf(4, 2));

    @Test
    void theMasterPlaylistIsHlsVersion7_oneVariantPerHeight_allWithTheAudioGroup() {
        String master = Manifests.master(FULL.subList(3, 5), 128);

        assertThat(master).isEqualTo("""
                #EXTM3U
                #EXT-X-VERSION:7
                #EXT-X-INDEPENDENT-SEGMENTS
                #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="audio",NAME="audio",DEFAULT=YES,AUTOSELECT=YES,CHANNELS="2",\
                URI="audio/index.m3u8"
                #EXT-X-STREAM-INF:BANDWIDTH=984000,AVERAGE-BANDWIDTH=928000,RESOLUTION=640x360,FRAME-RATE=30.000,\
                CODECS="avc1.64001e,mp4a.40.2",AUDIO="audio"
                v360/index.m3u8
                #EXT-X-STREAM-INF:BANDWIDTH=556000,AVERAGE-BANDWIDTH=528000,RESOLUTION=426x240,FRAME-RATE=30.000,\
                CODECS="avc1.64001e,mp4a.40.2",AUDIO="audio"
                v240/index.m3u8
                """);
    }

    @Test
    void ac1_theMasterPlaylistListsFiveVariants_highestFirst() {
        String master = Manifests.master(FULL, 128);

        assertThat(master.lines().filter(line -> line.startsWith("#EXT-X-STREAM-INF:"))).hasSize(5);
        assertThat(master.lines().filter(line -> !line.startsWith("#")))
                .containsExactly("v1080/index.m3u8", "v720/index.m3u8", "v480/index.m3u8", "v360/index.m3u8",
                        "v240/index.m3u8");
        assertThat(master).contains("RESOLUTION=1920x1080,FRAME-RATE=30.000,CODECS=\"avc1.640028,mp4a.40.2\"");
    }

    @Test
    void ac1_theDashManifestHasFiveVideoRepresentationsAndOneAudio_onTheSameFiles() throws Exception {
        Document mpd = xml(Manifests.mpd(FULL, 128, 12.5, 4));

        Element root = mpd.getDocumentElement();
        assertThat(root.getAttribute("type")).isEqualTo("static");
        assertThat(root.getAttribute("profiles")).isEqualTo("urn:mpeg:dash:profile:isoff-live:2011");
        assertThat(root.getAttribute("mediaPresentationDuration")).isEqualTo("PT12.500S");
        assertThat(root.getAttribute("minBufferTime")).isEqualTo("PT4S");

        NodeList sets = mpd.getElementsByTagName("AdaptationSet");
        assertThat(sets.getLength()).isEqualTo(2);
        Element video = (Element) sets.item(0);
        Element audio = (Element) sets.item(1);
        assertThat(video.getAttribute("contentType")).isEqualTo("video");
        assertThat(video.getAttribute("maxWidth")).isEqualTo("1920");
        assertThat(video.getAttribute("maxHeight")).isEqualTo("1080");
        assertThat(audio.getAttribute("contentType")).isEqualTo("audio");

        NodeList videos = video.getElementsByTagName("Representation");
        assertThat(videos.getLength()).isEqualTo(5);
        Element top = (Element) videos.item(0);
        assertThat(top.getAttribute("id")).isEqualTo("v1080");
        assertThat(top.getAttribute("bandwidth")).isEqualTo("5350000");
        assertThat(top.getAttribute("width")).isEqualTo("1920");
        assertThat(top.getAttribute("height")).isEqualTo("1080");
        assertThat(top.getAttribute("frameRate")).isEqualTo("30");
        assertThat(top.getAttribute("codecs")).isEqualTo("avc1.640028");
        Element template = (Element) top.getElementsByTagName("SegmentTemplate").item(0);
        assertThat(template.getAttribute("timescale")).isEqualTo("1000");
        assertThat(template.getAttribute("duration")).isEqualTo("4000");
        assertThat(template.getAttribute("startNumber")).isEqualTo("1");
        assertThat(template.getAttribute("initialization")).isEqualTo("v1080/init.mp4");
        assertThat(template.getAttribute("media")).isEqualTo("v1080/seg_$Number%05d$.m4s");

        Element sound = (Element) audio.getElementsByTagName("Representation").item(0);
        assertThat(sound.getAttribute("bandwidth")).isEqualTo("128000");
        assertThat(sound.getAttribute("codecs")).isEqualTo("mp4a.40.2");
        assertThat(sound.getAttribute("audioSamplingRate")).isEqualTo("48000");
        assertThat(((Element) sound.getElementsByTagName("AudioChannelConfiguration").item(0)).getAttribute("value"))
                .isEqualTo("2");
        assertThat(((Element) sound.getElementsByTagName("SegmentTemplate").item(0)).getAttribute("media"))
                .isEqualTo("audio/seg_$Number%05d$.m4s");
    }

    @Test
    void hlsAndDashNameTheSameFolders() throws Exception {
        String master = Manifests.master(FULL, 128);
        NodeList templates = xml(Manifests.mpd(FULL, 128, 12.5, 4)).getElementsByTagName("SegmentTemplate");

        for (int i = 0; i < templates.getLength(); i++) {
            String init = ((Element) templates.item(i)).getAttribute("initialization");
            String folder = init.substring(0, init.indexOf('/'));
            assertThat(master).contains(folder + "/index.m3u8");
        }
        assertThat(templates.getLength()).isEqualTo(6);
    }

    @Test
    void aShortVideosDurationIsWrittenToTheMillisecond() throws Exception {
        assertThat(xml(Manifests.mpd(FULL.subList(4, 5), 128, 3.2104, 4)).getDocumentElement()
                .getAttribute("mediaPresentationDuration")).isEqualTo("PT3.210S");
    }

    private static Document xml(String text) throws Exception {
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        factory.setNamespaceAware(true);
        return factory.newDocumentBuilder().parse(new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8)));
    }
}
