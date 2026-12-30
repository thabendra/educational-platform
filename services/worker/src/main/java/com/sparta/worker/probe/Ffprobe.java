package com.sparta.worker.probe;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;

import org.springframework.stereotype.Component;

/**
 * Runs FFprobe on one raw file and gives its JSON (WRK-02 main flow 1). The file is untrusted, so (NFR-SE-07):
 *
 * <ul>
 * <li>{@code -protocol_whitelist file}: FFprobe may open local files only, never the network (AC-3);</li>
 * <li>the arguments go to the process as a list, never through a shell;</li>
 * <li>the input is the job's own temp file (WRK-01), an absolute path, and FFprobe's output goes next to it, in the
 * job's own folder (wiped after the job), never in the shared temp folder;</li>
 * <li>2 minutes at most, then FFprobe and anything it started are killed;</li>
 * <li>the pod adds the rest: a non-root user, a read-only root file system, CPU and memory limits (chart).</li>
 * </ul>
 *
 * A file FFprobe can't read ends in {@link Unreadable}, which the probe turns into NOT_MP4: a broken file is
 * rejected, not retried.
 */
@Component
public class Ffprobe {

    static final Duration TIMEOUT = Duration.ofMinutes(2);
    /** FFprobe's JSON of a real video is a few KB; more is a file made to flood the Worker. */
    static final long MAX_OUTPUT_BYTES = 8L * 1024 * 1024;

    /** Runs one command and gives what it printed; the tests run FFprobe in a container through it. */
    @FunctionalInterface
    public interface Runner {

        /** @param folder where the output may be written: the job's own folder */
        String run(List<String> command, Path folder, Duration timeout)
                throws IOException, InterruptedException, Unreadable;
    }

    /** FFprobe ended with an error, gave no answer in time, or printed too much. */
    public static final class Unreadable extends Exception {

        Unreadable(String why) {
            super(why);
        }
    }

    private final Runner runner;

    public Ffprobe() {
        this(Ffprobe::local);
    }

    Ffprobe(Runner runner) {
        this.runner = runner;
    }

    /** The streams and the container of {@code source} as FFprobe's JSON. */
    public String read(Path source) throws IOException, InterruptedException, Unreadable {
        return runner.run(command(source), source.toAbsolutePath().getParent(), TIMEOUT);
    }

    static List<String> command(Path source) {
        return List.of("ffprobe", "-v", "error", "-protocol_whitelist", "file", "-show_format", "-show_streams",
                "-of", "json", source.toAbsolutePath().toString());
    }

    /**
     * Runs the command on this machine; what it prints goes to a file in {@code folder}, so a full pipe never blocks
     * it.
     */
    static String local(List<String> command, Path folder, Duration timeout)
            throws IOException, InterruptedException, Unreadable {
        Path output = Files.createTempFile(folder, "ffprobe-", ".json");
        try {
            Process process = new ProcessBuilder(command).redirectInput(ProcessBuilder.Redirect.DISCARD.file())
                    .redirectError(ProcessBuilder.Redirect.DISCARD).redirectOutput(output.toFile()).start();
            boolean ended;
            try {
                ended = process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                kill(process);
                throw e;
            }
            if (!ended) {
                kill(process);
                throw new Unreadable("no answer within " + timeout.toSeconds() + " s");
            }
            if (process.exitValue() != 0) {
                throw new Unreadable("exit code " + process.exitValue());
            }
            if (Files.size(output) > MAX_OUTPUT_BYTES) {
                throw new Unreadable("more than " + MAX_OUTPUT_BYTES + " bytes of output");
            }
            return Files.readString(output);
        } finally {
            Files.deleteIfExists(output);
        }
    }

    /** Kills the process and what it started, and waits a little so its output file can be deleted. */
    private static void kill(Process process) {
        process.descendants().forEach(ProcessHandle::destroyForcibly);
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
}
