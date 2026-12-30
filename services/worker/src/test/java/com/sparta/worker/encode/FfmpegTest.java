package com.sparta.worker.encode;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;

/**
 * The stall watchdog (WRK-03 AC-4, D123) on a stand-in process whose progress lines the test writes: a process that
 * keeps moving runs as long as it likes, one that stops moving is killed after the stall timeout, an error ends in
 * {@link Ffmpeg.Failed} with the end of its errors, and a stopped job kills it.
 */
class FfmpegTest {

    static final Duration STALL = Duration.ofMillis(600);
    static final Path FOLDER = Path.of("job");

    @Test
    void ac4_noProgressForTheStallTimeout_killsItAndTheTryFails() {
        StandIn process = new StandIn();
        Ffmpeg ffmpeg = new Ffmpeg((command, folder) -> process, STALL);
        long started = System.nanoTime();

        assertThatThrownBy(() -> ffmpeg.run(List.of("ffmpeg"), FOLDER)).isInstanceOf(Ffmpeg.Stalled.class)
                .hasMessageContaining("no progress");

        assertThat(process.killed).isTrue();
        assertThat(Duration.ofNanos(System.nanoTime() - started)).isBetween(STALL, STALL.multipliedBy(4));
    }

    @Test
    void aRunThatKeepsMovingIsNeverStopped_thereIsNoOverallLimit() throws Exception {
        StandIn process = new StandIn();
        Ffmpeg ffmpeg = new Ffmpeg((command, folder) -> process, STALL);
        Thread.ofVirtual().start(() -> {
            for (int i = 1; i <= 12; i++) {                      // 12 × 200 ms = 4 stall timeouts
                process.print("frame=" + i * 6 + "\nout_time_us=" + i * 200_000 + "\nprogress=continue\n");
                pause(200);
            }
            process.end(0);
        });

        ffmpeg.run(List.of("ffmpeg"), FOLDER);

        assertThat(process.killed).isFalse();
    }

    @Test
    void theSameLinesAgainAreNoProgress() {
        StandIn process = new StandIn();
        Ffmpeg ffmpeg = new Ffmpeg((command, folder) -> process, STALL);
        Thread.ofVirtual().start(() -> {
            for (int i = 0; i < 20 && !process.killed; i++) {    // FFmpeg stuck: the same position over and over
                process.print("frame=60\nout_time_us=2000000\nprogress=continue\n");
                pause(100);
            }
        });

        assertThatThrownBy(() -> ffmpeg.run(List.of("ffmpeg"), FOLDER)).isInstanceOf(Ffmpeg.Stalled.class);
        assertThat(process.killed).isTrue();
    }

    @Test
    void anErrorEndsInFailed_withTheEndOfFfmpegsErrors() {
        StandIn process = new StandIn();
        process.errors = "  /work/source.mp4: Invalid data found\n when processing input  ";
        process.end(1);

        assertThatThrownBy(() -> new Ffmpeg((command, folder) -> process, STALL).run(List.of("ffmpeg"), FOLDER))
                .isExactlyInstanceOf(Ffmpeg.Failed.class)
                .hasMessage("ffmpeg exit code 1: /work/source.mp4: Invalid data found when processing input");
    }

    @Test
    void aStoppedJobKillsFfmpeg_andTheInterruptGoesOn() throws Exception {
        StandIn process = new StandIn();
        Ffmpeg ffmpeg = new Ffmpeg((command, folder) -> process, Duration.ofMinutes(10));
        AtomicReference<Throwable> ended = new AtomicReference<>();
        CountDownLatch done = new CountDownLatch(1);
        Thread job = Thread.ofVirtual().start(() -> {
            try {
                ffmpeg.run(List.of("ffmpeg"), FOLDER);
            } catch (Exception e) {
                ended.set(e);
            } finally {
                done.countDown();
            }
        });
        process.started.await(5, TimeUnit.SECONDS);

        job.interrupt();

        assertThat(done.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(ended.get()).isInstanceOf(InterruptedException.class);
        assertThat(process.killed).isTrue();
    }

    @Test
    void theCommandStartsSafely_localFilesOnly_progressOnStdout() {
        assertThat(Ffmpeg.start()).containsSubsequence("ffmpeg", "-nostdin", "-progress", "pipe:1",
                "-protocol_whitelist", "file");
    }

    @Test
    void theErrorTailIsOneLine_cutToTheEnd() {
        assertThat(Ffmpeg.tail("")).isEmpty();
        String long_ = "x".repeat(1000) + " the end";
        assertThat(Ffmpeg.tail(long_)).startsWith("…").endsWith(" the end").hasSize(Ffmpeg.ERROR_TAIL_CHARS + 1);
        assertThatThrownBy(() -> new Ffmpeg((command, folder) -> new StandIn(), Duration.ZERO))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private static void pause(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** A process the test drives: its progress lines, its end, whether it was killed. */
    static final class StandIn implements Ffmpeg.Running {

        final LinkedBlockingQueue<Integer> bytes = new LinkedBlockingQueue<>();
        final CountDownLatch started = new CountDownLatch(1);
        final CountDownLatch ended = new CountDownLatch(1);
        volatile boolean killed;
        volatile int exit = -1;
        volatile String errors = "";
        final AtomicBoolean closed = new AtomicBoolean();

        void print(String text) {
            for (byte b : text.getBytes(StandardCharsets.UTF_8)) {
                bytes.add(b & 0xff);
            }
        }

        void end(int code) {
            exit = code;
            if (closed.compareAndSet(false, true)) {
                bytes.add(-1);
            }
            ended.countDown();
        }

        @Override
        public InputStream progress() {
            return new InputStream() {
                /** What has come, at least one byte: never waits for a full buffer. */
                @Override
                public int read(byte[] buffer, int offset, int length) throws IOException {
                    if (length == 0) {
                        return 0;
                    }
                    int first = read();
                    if (first < 0) {
                        return -1;
                    }
                    buffer[offset] = (byte) first;
                    int count = 1;
                    while (count < length && !bytes.isEmpty() && bytes.peek() >= 0) {
                        buffer[offset + count++] = (byte) (int) bytes.poll();
                    }
                    return count;
                }

                @Override
                public int read() throws IOException {
                    try {
                        int next = bytes.take();
                        if (next < 0) {
                            bytes.add(-1);
                        }
                        return next;
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IOException(e);
                    }
                }
            };
        }

        @Override
        public boolean waitFor(Duration wait) throws InterruptedException {
            started.countDown();
            return ended.await(wait.toMillis(), TimeUnit.MILLISECONDS);
        }

        @Override
        public int exitCode() {
            return exit;
        }

        @Override
        public void kill() {
            killed = true;
            end(137);
        }

        @Override
        public String errorTail() {
            return Ffmpeg.tail(errors);
        }
    }
}
