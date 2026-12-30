package com.sparta.worker.encode;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.stream.Stream;

import org.testcontainers.containers.BindMode;
import org.testcontainers.containers.Container.ExecResult;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.images.builder.ImageFromDockerfile;

import com.github.dockerjava.api.DockerClient;
import com.sparta.worker.WorkerProperties;

import io.micrometer.core.instrument.MeterRegistry;
import com.github.dockerjava.api.async.ResultCallback;

/**
 * The Worker's FFmpeg for the encode tests (WRK-03): the image of WRK-02's tests (eclipse-temurin:25-jre with Ubuntu's
 * ffmpeg, as deploy/docker/Dockerfile.service), without a network, with a folder of this machine mounted at /work.
 * {@link #launcher} runs a command in it as {@link Ffmpeg.Launcher} does on a pod: its stdout readable while it runs
 * (the watchdog reads it), its exit code, and a kill that ends the process inside the container. Paths under the
 * folder are given to it as /work paths.
 *
 * <p>On Linux the container runs as this user, so the files it writes can be deleted by the test.
 */
public final class FfmpegContainer implements AutoCloseable {

    static final ImageFromDockerfile IMAGE = new ImageFromDockerfile("sparta-worker-ffmpeg-test", false)
            .withDockerfileFromBuilder(image -> image.from("eclipse-temurin:25-jre")
                    .run("apt-get update && apt-get install -y --no-install-recommends ffmpeg "
                            + "&& rm -rf /var/lib/apt/lists/*")
                    .build());

    public final Path folder;
    private final GenericContainer<?> container;

    public FfmpegContainer() throws IOException {
        folder = Files.createTempDirectory("sparta-encode-");
        String user = user(folder);
        container = new GenericContainer<>(IMAGE).withNetworkMode("none").withCommand("sleep", "infinity")
                .withFileSystemBind(folder.toAbsolutePath().toString(), "/work", BindMode.READ_WRITE)
                .withCreateContainerCmdModifier(create -> {
                    if (user != null) {
                        create.withUser(user);
                    }
                });
        container.start();
    }

    /** uid:gid of this user where the file system has them (Linux, macOS); null elsewhere (Windows). */
    private static String user(Path folder) {
        try {
            return Files.getAttribute(folder, "unix:uid") + ":" + Files.getAttribute(folder, "unix:gid");
        } catch (UnsupportedOperationException | IllegalArgumentException | IOException e) {
            return null;
        }
    }

    /** The /work path of a file under {@link #folder}. */
    public String inside(Path path) {
        String relative = folder.toAbsolutePath().relativize(path.toAbsolutePath()).toString().replace('\\', '/');
        return relative.isEmpty() ? "/work" : "/work/" + relative;
    }

    /** A shell command in the container; it must succeed. */
    public ExecResult shell(String command) throws IOException, InterruptedException {
        ExecResult result = container.execInContainer("sh", "-c", command);
        assertThat(result.getExitCode()).as(result.getStderr()).isZero();
        return result;
    }

    /** Runs a command to its end, without checking it. */
    public ExecResult exec(String... command) throws IOException, InterruptedException {
        return container.execInContainer(command);
    }

    /** The {@link Ffmpeg.Launcher} that runs the Worker's commands in the container. */
    public Ffmpeg.Launcher launcher() {
        return (command, logs) -> start(command.stream().map(this::translate).toList());
    }

    /** A host path under {@link #folder} inside an argument, as its /work path. */
    public String translate(String argument) {
        String host = folder.toAbsolutePath().toString();
        int at = argument.indexOf(host);
        return at < 0 ? argument
                : argument.substring(0, at) + "/work" + argument.substring(at + host.length()).replace('\\', '/');
    }

    /**
     * Starts the command detached, its stdout and stderr into files of the mounted folder: Docker Desktop's exec
     * stream breaks off ("premature end of chunk"), a file does not. The progress is that file, followed as it grows.
     */
    private Ffmpeg.Running start(List<String> command) throws IOException {
        DockerClient docker = container.getDockerClient();
        String run = ".run-" + UUID.randomUUID();
        Path out = folder.resolve(run + ".out");
        Path err = folder.resolve(run + ".err");
        Files.createFile(out);
        Files.createFile(err);
        List<String> wrapped = new ArrayList<>(List.of("sh", "-c", "echo $$ > /tmp/" + run + ".pid; exec \"$@\" > "
                + inside(out) + " 2> " + inside(err), "sh"));
        wrapped.addAll(command);
        String exec = docker.execCreateCmd(container.getContainerId()).withCmd(wrapped.toArray(String[]::new))
                .exec().getId();
        try {
            docker.execStartCmd(exec).withDetach(true).exec(new ResultCallback.Adapter<>()).awaitCompletion();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException(e);
        }
        return new Ffmpeg.Running() {
            @Override
            public InputStream progress() {
                return new Followed(out, () -> running(docker, exec));
            }

            @Override
            public boolean waitFor(Duration wait) throws InterruptedException {
                long end = System.nanoTime() + wait.toNanos();
                while (running(docker, exec)) {
                    if (System.nanoTime() >= end) {
                        return false;
                    }
                    Thread.sleep(20);
                }
                return true;
            }

            @Override
            public int exitCode() {
                Long code = docker.inspectExecCmd(exec).exec().getExitCodeLong();
                return code == null ? -1 : code.intValue();
            }

            @Override
            public void kill() {
                try {
                    container.execInContainer("sh", "-c", "kill -9 $(cat /tmp/" + run + ".pid)");
                    waitFor(Duration.ofSeconds(5));
                } catch (IOException e) {
                    throw new IllegalStateException(e);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }

            @Override
            public String errorTail() {
                try {
                    return Ffmpeg.tail(Files.readString(err, StandardCharsets.UTF_8));
                } catch (IOException e) {
                    return "";
                }
            }

            @Override
            public void close() {
                try {
                    Files.deleteIfExists(out);
                    Files.deleteIfExists(err);
                } catch (IOException e) {
                    // The folder is deleted at the end anyway.
                }
            }
        };
    }

    private static boolean running(DockerClient docker, String exec) {
        return Boolean.TRUE.equals(docker.inspectExecCmd(exec).exec().isRunning());
    }

    /** The Worker's Encoder on this container's FFmpeg, with the settings' stall timeout. */
    public Encoder encoder(WorkerProperties settings, MeterRegistry meters) {
        return encoder(launcher(), settings, meters);
    }

    /** The Worker's Encoder on another launcher (one that wraps {@link #launcher}, say). */
    public static Encoder encoder(Ffmpeg.Launcher launcher, WorkerProperties settings, MeterRegistry meters) {
        return new Encoder(new Ffmpeg(launcher, settings.encode().stallTimeout()), settings, meters);
    }

    @Override
    public void close() throws IOException {
        container.stop();
        try (Stream<Path> files = Files.walk(folder)) {
            for (Path file : files.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(file);
            }
        }
    }

    /** A file read as it grows, like tail -f, until the command has ended and everything is read. */
    private static final class Followed extends InputStream {

        private final Path file;
        private final BooleanSupplier running;
        private InputStream in;

        Followed(Path file, BooleanSupplier running) {
            this.file = file;
            this.running = running;
        }

        @Override
        public int read() throws IOException {
            byte[] one = new byte[1];
            return read(one, 0, 1) < 0 ? -1 : one[0] & 0xff;
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            if (in == null) {
                in = Files.newInputStream(file);
            }
            while (true) {
                boolean ended = !running.getAsBoolean();
                int count = in.read(buffer, offset, length);
                if (count > 0 || length == 0) {
                    return count;
                }
                if (ended) {
                    return -1;          // it had ended before this read found nothing: all is read
                }
                try {
                    Thread.sleep(50);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException(e);
                }
            }
        }

        @Override
        public void close() throws IOException {
            if (in != null) {
                in.close();
            }
        }
    }
}
