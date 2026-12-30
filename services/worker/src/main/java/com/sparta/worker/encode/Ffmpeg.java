package com.sparta.worker.encode;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Runs one FFmpeg command with the stall watchdog (WRK-03, D123, BR-PR-04). FFmpeg reports its progress on stdout
 * ({@code -progress pipe:1}); a reader notes the time whenever the encoded position ({@code out_time_us}) or the
 * frame count moves. With no move for worker.encode.stall-timeout-min FFmpeg is killed and the try fails
 * ({@link Stalled}: WRK-06 retries it). There is no overall limit: a long video only has to keep moving.
 *
 * <pre>
 * start ─▶ progress lines ─▶ moved? note the time
 *   │ every check: ended?  exit 0 → done · else → Failed (the end of FFmpeg's errors)
 *   │              no move for the stall timeout → kill → Stalled
 *   └ interrupted (the job is stopped) → kill, the interrupt goes on
 * </pre>
 *
 * The command never goes through a shell; FFmpeg's errors go to a file in the job's folder (wiped after the job),
 * never into a rendition's folder (that one is uploaded).
 */
public class Ffmpeg {

    /** The end of FFmpeg's error output kept for the failure's message. */
    static final int ERROR_TAIL_CHARS = 600;

    /** Starts a command. On a pod: a process here ({@link #local}); in the tests: FFmpeg in a container. */
    @FunctionalInterface
    public interface Launcher {

        /** @param folder the job's own folder, for FFmpeg's error output */
        Running start(List<String> command, Path folder) throws IOException;
    }

    /** A started command; closed when the run is over, whatever its end. */
    public interface Running extends AutoCloseable {

        /** What it prints on stdout: FFmpeg's progress lines. Ends when it ends. */
        InputStream progress();

        /** @return true when it has ended within {@code wait} */
        boolean waitFor(Duration wait) throws InterruptedException;

        /** Its exit code, once it has ended. */
        int exitCode();

        /** Stops it at once, with whatever it started. */
        void kill();

        /** The end of what it printed on stderr, for a failure's message; empty when nothing. */
        String errorTail();

        /** Removes what the run left (its error file). */
        @Override
        default void close() {
        }
    }

    /** FFmpeg ended with an error: the try fails (WRK-06). */
    public static class Failed extends IOException {

        Failed(String message) {
            super(message);
        }
    }

    /** No progress for the stall timeout: FFmpeg was killed and the try fails (AC-4). */
    public static final class Stalled extends Failed {

        Stalled(Duration timeout) {
            super("ffmpeg showed no progress for " + (timeout.toSeconds() >= 60 ? timeout.toMinutes() + " min"
                    : timeout.toMillis() / 1000.0 + " s") + ": stopped");
        }
    }

    private final Launcher launcher;
    private final Duration stallTimeout;
    private final Duration check;

    public Ffmpeg(Launcher launcher, Duration stallTimeout) {
        if (stallTimeout.isZero() || stallTimeout.isNegative()) {
            throw new IllegalArgumentException("the stall timeout must be positive, not " + stallTimeout);
        }
        this.launcher = launcher;
        this.stallTimeout = stallTimeout;
        // Checked 20 times within the timeout, at least every second: 10 min → every 1 s, 2 s (a test) → 100 ms.
        this.check = Duration.ofMillis(Math.clamp(stallTimeout.toMillis() / 20, 10, 1000));
    }

    /**
     * The arguments every run starts with: no keyboard, errors only, progress on stdout, and local files only for
     * the input (WRK-02's sandbox rules, NFR-SE-07).
     */
    public static List<String> start() {
        return List.of("ffmpeg", "-nostdin", "-hide_banner", "-v", "error", "-nostats", "-progress", "pipe:1",
                "-protocol_whitelist", "file");
    }

    /** Runs {@code command} to its end; a stall or an error is an exception. */
    public void run(List<String> command, Path folder) throws IOException, InterruptedException {
        try (Running running = launcher.start(command, folder)) {
            AtomicLong moved = new AtomicLong(System.nanoTime());
            Thread reader = Thread.ofVirtual().name("ffmpeg-progress").start(() -> read(running.progress(), moved));
            try {
                while (!running.waitFor(check)) {
                    if (System.nanoTime() - moved.get() > stallTimeout.toNanos()) {
                        running.kill();
                        throw new Stalled(stallTimeout);
                    }
                }
            } catch (InterruptedException e) {
                running.kill();
                throw e;
            } finally {
                reader.join(Duration.ofSeconds(5));
            }
            if (running.exitCode() != 0) {
                String errors = running.errorTail();
                throw new Failed("ffmpeg exit code " + running.exitCode()
                        + (errors.isEmpty() ? "" : ": " + errors));
            }
        }
    }

    /** Notes the time whenever out_time_us or frame changes; reads to the end so FFmpeg never blocks on the pipe. */
    static void read(InputStream progress, AtomicLong moved) {
        try (BufferedReader lines = new BufferedReader(new InputStreamReader(progress, StandardCharsets.UTF_8))) {
            String position = "";
            String frame = "";
            for (String line = lines.readLine(); line != null; line = lines.readLine()) {
                if (line.startsWith("out_time_us=") && !line.equals(position)) {
                    position = line;
                    moved.set(System.nanoTime());
                } else if (line.startsWith("frame=") && !line.equals(frame)) {
                    frame = line;
                    moved.set(System.nanoTime());
                }
            }
        } catch (IOException e) {
            // The process ended or was killed: the exit code tells the rest.
        }
    }

    /** FFmpeg on this machine (the Worker's image has it, A-16). */
    public static Running local(List<String> command, Path folder) throws IOException {
        Path errors = Files.createTempFile(folder, "ffmpeg-", ".log");
        Process process = new ProcessBuilder(command).redirectInput(ProcessBuilder.Redirect.DISCARD.file())
                .redirectError(errors.toFile()).start();
        return new LocalRun(process, errors);
    }

    private record LocalRun(Process process, Path errors) implements Running {

        @Override
        public InputStream progress() {
            return process.getInputStream();
        }

        @Override
        public boolean waitFor(Duration wait) throws InterruptedException {
            return process.waitFor(wait.toMillis(), TimeUnit.MILLISECONDS);
        }

        @Override
        public int exitCode() {
            return process.exitValue();
        }

        @Override
        public void kill() {
            List<ProcessHandle> started = new ArrayList<>(process.descendants().toList());
            started.forEach(ProcessHandle::destroyForcibly);
            process.destroyForcibly();
            boolean interrupted = Thread.interrupted();
            try {
                process.waitFor(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                interrupted = true;
            } finally {
                if (interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
        }

        @Override
        public String errorTail() {
            try {
                return tail(Files.readString(errors, StandardCharsets.UTF_8));
            } catch (IOException e) {
                return "";
            }
        }

        @Override
        public void close() {
            try {
                Files.deleteIfExists(errors);
            } catch (IOException e) {
                // The job's folder is wiped after the job anyway.
            }
        }
    }

    /** The last {@link #ERROR_TAIL_CHARS} characters, on one line. */
    public static String tail(String errors) {
        String flat = errors.strip().replaceAll("\\s+", " ");
        return flat.length() <= ERROR_TAIL_CHARS ? flat : "…" + flat.substring(flat.length() - ERROR_TAIL_CHARS);
    }
}
