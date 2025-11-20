package com.codepulse.pipeline;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/** Runs an external analyser and collects its output under a hard deadline. */
final class ProcessRunner {

    /** Caps captured console output so a runaway analyser cannot exhaust heap. */
    private static final int MAX_OUTPUT_BYTES = 1024 * 1024;

    private ProcessRunner() {
    }

    /**
     * @param exitCode process exit status, or -1 when it was killed
     * @param output   combined stdout and stderr
     * @param timedOut true when the deadline elapsed and the process was killed
     */
    record Result(int exitCode, String output, boolean timedOut) {
    }

    /**
     * Executes {@code command} in {@code workdir}.
     *
     * <p>Output is drained on a separate virtual thread. Reading the pipe only
     * after {@code waitFor} returns would deadlock as soon as an analyser
     * writes more than the pipe buffer, which PMD does routinely on large
     * rulesets.
     */
    static Result run(List<String> command, Path workdir, Duration timeout)
            throws IOException, InterruptedException {

        ProcessBuilder builder = new ProcessBuilder(command)
                .directory(workdir.toFile())
                .redirectErrorStream(true);

        Process process = builder.start();

        CompletableFuture<String> output = CompletableFuture.supplyAsync(
                () -> drain(process.getInputStream()),
                task -> Thread.ofVirtual().start(task));

        boolean finished = process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS);
        if (!finished) {
            process.destroyForcibly();
            process.waitFor(2, TimeUnit.SECONDS);
            return new Result(-1, output.getNow(""), true);
        }

        String captured;
        try {
            captured = output.get(2, TimeUnit.SECONDS);
        } catch (Exception e) {
            captured = "";
        }
        return new Result(process.exitValue(), captured, false);
    }

    private static String drain(InputStream stream) {
        try (stream) {
            byte[] bytes = stream.readNBytes(MAX_OUTPUT_BYTES);
            return new String(bytes, StandardCharsets.UTF_8);
        } catch (IOException e) {
            return "";
        }
    }
}
