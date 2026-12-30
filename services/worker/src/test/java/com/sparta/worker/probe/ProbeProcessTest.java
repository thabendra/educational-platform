package com.sparta.worker.probe;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * How the Worker runs a process (the production runner), with a small Java program in place of FFprobe: what it
 * prints is the answer; an error exit, no answer within the time, or too much output is {@link Ffprobe.Unreadable};
 * a process that hangs is killed.
 */
class ProbeProcessTest {

    static final String FAKE = """
            import java.nio.file.*;

            public class Fake {
                public static void main(String[] args) throws Exception {
                    switch (args[0]) {
                        case "answer" -> System.out.print("{\\"streams\\": []}");
                        case "fail" -> System.exit(3);
                        case "hang" -> {
                            Files.writeString(Path.of(args[1]), Long.toString(ProcessHandle.current().pid()));
                            Thread.sleep(600_000);
                        }
                        default -> {
                            byte[] block = new byte[1 << 20];
                            for (int i = 0; i < 9; i++) {
                                System.out.write(block);
                            }
                            System.out.flush();
                        }
                    }
                }
            }
            """;

    @TempDir
    static Path folder;
    static Path fake;

    @BeforeAll
    static void writeTheFake() throws Exception {
        fake = Files.writeString(folder.resolve("Fake.java"), FAKE);
    }

    static List<String> fake(String... args) {
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        return List.of(java, fake.toString(), args[0], args.length > 1 ? args[1] : "-");
    }

    @Test
    void whatTheProcessPrintsIsTheAnswer() throws Exception {
        assertThat(Ffprobe.local(fake("answer"), folder, Duration.ofMinutes(1))).isEqualTo("{\"streams\": []}");
    }

    @Test
    void anErrorExitIsUnreadable() {
        assertThatThrownBy(() -> Ffprobe.local(fake("fail"), folder, Duration.ofMinutes(1)))
                .isInstanceOf(Ffprobe.Unreadable.class).hasMessage("exit code 3");
    }

    @Test
    void tooMuchOutputIsUnreadable() {
        assertThatThrownBy(() -> Ffprobe.local(fake("flood"), folder, Duration.ofMinutes(1)))
                .isInstanceOf(Ffprobe.Unreadable.class).hasMessageContaining("bytes of output");
    }

    @Test
    void aProcessWithoutAnAnswerInTimeIsKilled() throws Exception {
        Path pidFile = folder.resolve("hang.pid");
        assertThatThrownBy(() -> Ffprobe.local(fake("hang", pidFile.toString()), folder, Duration.ofSeconds(8)))
                .isInstanceOf(Ffprobe.Unreadable.class).hasMessage("no answer within 8 s");
        long pid = Long.parseLong(Files.readString(pidFile));
        await().atMost(Duration.ofSeconds(10))
                .until(() -> ProcessHandle.of(pid).map(process -> !process.isAlive()).orElse(true));
    }

    @Test
    void theOutputIsWrittenInTheJobsFolderAndRemoved(@TempDir Path job) throws Exception {
        assertThat(Ffprobe.local(fake("answer"), job, Duration.ofMinutes(1))).isEqualTo("{\"streams\": []}");

        try (var left = Files.list(job)) {
            assertThat(left).as("the output file is gone after the read").isEmpty();
        }
    }

    @Test
    void theTimeLimitIsTwoMinutes() {
        assertThat(Ffprobe.TIMEOUT).isEqualTo(Duration.ofMinutes(2));
    }
}
