package com.sparta.video.myvideos;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

/** The vendor list's settings (VID-08). */
class ListSettingsTest {

    static ListSettings defaults() {
        return new ListSettings(new ListSettings.MyVideos(20), new ListSettings.Search(10, 3),
                new ListSettings.Media("https://media.sparta.example"), new ListSettings.Dashboard(5),
                new ListSettings.AdminList(20));
    }

    @Test
    void theMediaAddressIsTheBasePlusTheKey() {
        ListSettings.Media media = new ListSettings.Media(" http://localhost:4566/sparta-media/ ");
        assertThat(media.baseUrl()).isEqualTo("http://localhost:4566/sparta-media");
        assertThat(media.url("thumbnails/a/1.jpg")).isEqualTo("http://localhost:4566/sparta-media/thumbnails/a/1.jpg");
        assertThat(media.url(null)).isEmpty();
        assertThat(media.url(" ")).isEmpty();
    }

    @Test
    void wrongValuesStopTheStart() {
        assertThatThrownBy(() -> new ListSettings.Media("media.sparta.example")).hasMessageContaining("http(s)");
        assertThatThrownBy(() -> new ListSettings.Media(null)).hasMessageContaining("base-url");
        assertThatThrownBy(() -> new ListSettings.MyVideos(0)).hasMessageContaining("page-size must be 1 to 100");
        assertThatThrownBy(() -> new ListSettings.MyVideos(101)).hasMessageContaining("page-size");
        assertThatThrownBy(() -> new ListSettings.MyVideos(null)).hasMessageContaining("page-size");
        assertThatThrownBy(() -> new ListSettings.Search(0, 3)).hasMessageContaining("suggestions-max");
        assertThatThrownBy(() -> new ListSettings.Search(10, 0)).hasMessageContaining("channels-max");
        assertThatThrownBy(() -> new ListSettings(null, new ListSettings.Search(1, 3), null, null, null))
                .hasMessageContaining("must be set");
        assertThat(defaults().myVideos().pageSize()).isEqualTo(20);
        assertThat(defaults().dashboard().topVideos()).isEqualTo(5);
        assertThat(defaults().adminList().pageSize()).isEqualTo(20);
        assertThatThrownBy(() -> new ListSettings.AdminList(0)).hasMessageContaining("admin-list.page-size");
        assertThatThrownBy(() -> new ListSettings.AdminList(101)).hasMessageContaining("admin-list.page-size");
        assertThatThrownBy(() -> new ListSettings.Dashboard(0)).hasMessageContaining("top-videos must be 1 to 20");
        assertThatThrownBy(() -> new ListSettings.Dashboard(21)).hasMessageContaining("top-videos");
        assertThatThrownBy(() -> new ListSettings.Dashboard(null)).hasMessageContaining("top-videos");
    }
}
