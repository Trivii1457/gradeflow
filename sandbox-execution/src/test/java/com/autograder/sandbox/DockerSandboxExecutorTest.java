package com.autograder.sandbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Exercises the real Docker sandbox. Skipped when Docker or the image is unavailable. */
class DockerSandboxExecutorTest extends AbstractSandboxExecutorTest {

    @Override
    SandboxExecutor create(SandboxProperties props) {
        assumeTrue(imageAvailable(), "Docker image gradeflow-python-sandbox not available");
        return new DockerSandboxExecutor(props);
    }

    @Test
    @Override
    void oversizedResultIsInfrastructureFailure() {
        super.oversizedResultIsInfrastructureFailure();
        assertNoContainersLeft();
    }

    @Test
    void containerTimeoutIsInfrastructureFailureAndContainerIsRemoved() throws Exception {
        // The program outlives the assertions, so only an explicit removal can make the container vanish.
        props.setTestSeconds(60);
        props.setTotalSeconds(60);
        var existed = java.util.concurrent.CompletableFuture.supplyAsync(() -> {
            for (int i = 0; i < 40; i++) {
                if (!containerIds().isEmpty()) {
                    return true;
                }
                sleep(100);
            }
            return false;
        });
        assertThatThrownBy(() -> ((DockerSandboxExecutor) executor).run(
                Map.of("main.py", "import time\ntime.sleep(60)\n"), List.of(""), 6))
                .isInstanceOf(SandboxException.class);
        assertThat(existed.get()).as("container was running before the timeout").isTrue();
        assertNoContainersLeft();
    }

    @Test
    void blockedCommonPoolDoesNotStarveTheContainerIo() throws Exception {
        var release = new java.util.concurrent.CountDownLatch(1);
        int blockers = java.util.concurrent.ForkJoinPool.commonPool().getParallelism() * 2 + 2;
        for (int i = 0; i < blockers; i++) {
            java.util.concurrent.CompletableFuture.runAsync(() -> {
                try {
                    release.await();
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            });
        }
        try {
            assertThat(((DockerSandboxExecutor) executor).run(Map.of("main.py", "print('ok')\n"), List.of(""), 20).get(0).stdout())
                    .isEqualTo("ok\n");
        } finally {
            release.countDown();
        }
    }

    @Test
    void nonZeroContainerExitIsInfrastructureFailure() {
        props.setMemory("not-a-size"); // docker refuses to start
        assertThatThrownBy(() -> executor.run(Map.of("main.py", "print('ok')"), List.of("")))
                .isInstanceOf(SandboxException.class);
    }

    @Test
    void commandContainsIsolationAndResourceLimits() {
        List<String> command = new DockerSandboxExecutor(new SandboxProperties()).buildCommand("gradeflow-test");

        assertThat(command).containsSubsequence(
                "--network", "none",
                "--user", "10001",
                "--cap-drop", "ALL",
                "--security-opt", "no-new-privileges",
                "--memory", "256m",
                "--memory-swap", "256m",
                "--cpus", "0.5",
                "--pids-limit", "64",
                "--read-only",
                "--tmpfs", "/tmp:rw,noexec,nosuid,size=64m");
    }

    private static void assertNoContainersLeft() {
        for (int i = 0; i < 20; i++) {
            if (containerIds().isEmpty()) {
                return;
            }
            sleep(250);
        }
        throw new AssertionError("sandbox container left behind");
    }

    private static String containerIds() {
        try {
            Process p = new ProcessBuilder("docker", "ps", "-aq", "--filter", "ancestor=gradeflow-python-sandbox").start();
            String ids = new String(p.getInputStream().readAllBytes()).trim();
            p.waitFor();
            return ids;
        } catch (IOException | InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    private static boolean imageAvailable() {
        try {
            Process p = new ProcessBuilder("docker", "image", "inspect", "gradeflow-python-sandbox")
                    .redirectErrorStream(true).start();
            return p.waitFor(20, TimeUnit.SECONDS) && p.exitValue() == 0;
        } catch (Exception e) {
            return false;
        }
    }
}
