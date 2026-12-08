package com.autograder.sandbox;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * Runs student Python in one throwaway Docker container per submission: no network, non-root user,
 * resource limits. The project and all inputs go in as JSON on stdin; {@code runner.py} executes each
 * case and answers with one JSON on stdout.
 */
@Component
@ConditionalOnProperty(name = "sandbox.provider", havingValue = "docker", matchIfMissing = true)
public class DockerSandboxExecutor implements SandboxExecutor {

    // Pipe I/O blocks until the container exits, so it must not borrow ForkJoinPool.commonPool threads.
    // Platform threads on purpose: blocking pipe reads pin virtual threads' carriers in Java 21.
    private static final Executor IO = task -> {
        Thread t = new Thread(task, "sandbox-io");
        t.setDaemon(true);
        t.start();
    };

    private final SandboxProperties props;
    private final SandboxRunner runner;

    public DockerSandboxExecutor(SandboxProperties props) {
        this.props = props;
        this.runner = new SandboxRunner(props);
    }

    @Override
    public List<SandboxResult> run(Map<String, String> files, List<String> stdins) {
        return run(files, stdins, props.getTotalSeconds() + 10L);
    }

    List<SandboxResult> run(Map<String, String> files, List<String> stdins, long containerTimeoutSeconds) {
        if (stdins.isEmpty()) {
            throw new IllegalArgumentException("At least one stdin is required");
        }
        String container = "gradeflow-" + UUID.randomUUID();
        byte[] payload = runner.payload(files, stdins);
        boolean ok = false;
        Process p = null;
        try {
            p = new ProcessBuilder(buildCommand(container)).start();
            Process started = p;
            CompletableFuture<Void> written = CompletableFuture.runAsync(() -> writeStdin(started, payload), IO);
            CompletableFuture<byte[]> out = readAsync(p.getInputStream(), props.getMaxResultBytes() + 1);
            CompletableFuture<byte[]> err = readAsync(p.getErrorStream(), 2048);

            byte[] result = out.get(containerTimeoutSeconds, TimeUnit.SECONDS);
            if (result.length > props.getMaxResultBytes()) {
                throw new SandboxException("Sandbox output exceeded " + props.getMaxResultBytes() + " bytes");
            }
            if (!p.waitFor(10, TimeUnit.SECONDS)) {
                throw new SandboxException("Sandbox container did not exit");
            }
            written.get(10, TimeUnit.SECONDS);
            if (p.exitValue() != 0) {
                throw new SandboxException("Sandbox container exited with " + p.exitValue() + ": "
                        + new String(err.get(5, TimeUnit.SECONDS), StandardCharsets.UTF_8));
            }
            List<SandboxResult> results = runner.parse(new String(result, StandardCharsets.UTF_8), stdins.size());
            ok = true;
            return results;
        } catch (IOException | ExecutionException e) {
            throw new SandboxException("Sandbox container failed", e);
        } catch (TimeoutException e) {
            throw new SandboxException("Sandbox timed out after " + containerTimeoutSeconds + "s", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new SandboxException("Sandbox execution was interrupted", e);
        } finally {
            if (!ok) {
                removeContainer(container);
                if (p != null) {
                    p.destroyForcibly(); // also frees the reader threads if docker rm failed
                }
            }
        }
    }

    List<String> buildCommand(String container) {
        List<String> command = new ArrayList<>(List.of(
                "docker", "run", "--rm", "-i", "--name", container,
                "--network", "none", "--user", "10001",
                "--cap-drop", "ALL", "--security-opt", "no-new-privileges",
                "--memory", props.getMemory(),
                "--memory-swap", props.getMemorySwap(),
                "--cpus", props.getCpus(),
                "--pids-limit", String.valueOf(props.getPidsLimit())));
        if (props.isReadOnly()) {
            command.add("--read-only");
        }
        command.addAll(List.of("--tmpfs", props.getTmpfs(), props.getImage(), "-c", runner.command()));
        return List.copyOf(command);
    }

    private void writeStdin(Process p, byte[] payload) {
        try (OutputStream in = p.getOutputStream()) {
            in.write(payload);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    // Reads at most `limit` bytes; an over-limit stream makes the caller fail and remove the container.
    private static CompletableFuture<byte[]> readAsync(InputStream stream, int limit) {
        return CompletableFuture.supplyAsync(() -> {
            try (stream) {
                return stream.readNBytes(limit);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }, IO);
    }

    private void removeContainer(String name) {
        try {
            new ProcessBuilder("docker", "rm", "-f", name)
                    .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .start().waitFor(10, TimeUnit.SECONDS);
        } catch (IOException e) {
            // best effort
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
