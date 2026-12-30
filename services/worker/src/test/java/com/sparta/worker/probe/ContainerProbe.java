package com.sparta.worker.probe;

import org.testcontainers.containers.Container.ExecResult;

import com.sparta.worker.WorkerProperties;
import com.sparta.worker.encode.FfmpegContainer;

/** The Worker's Probe with FFprobe in an {@link FfmpegContainer}: the job's files are under its mounted folder. */
public final class ContainerProbe {

    private ContainerProbe() {
    }

    public static Probe of(FfmpegContainer ffmpeg, WorkerProperties settings) {
        return new Probe(new Ffprobe((command, folder, timeout) -> {
            ExecResult result = ffmpeg.exec(command.stream().map(ffmpeg::translate).toArray(String[]::new));
            if (result.getExitCode() != 0) {
                throw new Ffprobe.Unreadable("exit code " + result.getExitCode());
            }
            return result.getStdout();
        }), settings);
    }
}
