package com.autograder.sandbox;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.MappingIterator;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.atomic.AtomicReference;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

/**
 * Runs student Python in one disposable Railway VM per submission (Railway services have no Docker).
 * Same {@code runner.py} as the Docker executor; the VM is always destroyed in {@code finally}, and its
 * idle timeout is the safety net for a worker that dies first.
 */
@Component
@ConditionalOnProperty(name = "sandbox.provider", havingValue = "railway")
public class RailwaySandboxExecutor implements SandboxExecutor {

    private static final Logger LOG = LoggerFactory.getLogger(RailwaySandboxExecutor.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    static final String GRAPHQL = "https://backboard.railway.com/graphql/v2";
    static final String SESSIONS = "https://backboard.railway.com/api/v1/shell-sessions";
    private static final String PROJECT_TOKEN = "Project-Access-Token";
    private static final long RUNNING_WAIT_NANOS = TimeUnit.SECONDS.toNanos(60);
    private static final ScheduledExecutorService WATCHDOG = Executors.newSingleThreadScheduledExecutor(task -> {
        Thread t = new Thread(task, "railway-log-watchdog");
        t.setDaemon(true);
        return t;
    });
    private static final int CONNECT_MS = 10_000;
    private static final int READ_MS = 30_000;
    private static final int LOG_MARGIN_MS = 30_000;

    private final SandboxProperties props;
    private final SandboxRunner runner;
    private final RestClient api;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofMillis(CONNECT_MS))
            .followRedirects(HttpClient.Redirect.NEVER).version(HttpClient.Version.HTTP_1_1).build();
    private final long pollMillis;
    private final long streamMillis;

    @Autowired
    public RailwaySandboxExecutor(SandboxProperties props) {
        this(props, client(READ_MS), 500,
                (props.getTotalSeconds() + 10) * 1000L + LOG_MARGIN_MS);
    }

    RailwaySandboxExecutor(SandboxProperties props, RestClient api, long pollMillis, long streamMillis) {
        if (isBlank(props.getRailwayToken())) {
            throw new IllegalStateException("RAILWAY_SANDBOX_TOKEN is required when SANDBOX_PROVIDER=railway");
        }
        if (isBlank(props.getRailwayEnvironmentId())) {
            throw new IllegalStateException("RAILWAY_ENVIRONMENT_ID is required when SANDBOX_PROVIDER=railway");
        }
        this.props = props;
        this.runner = new SandboxRunner(props);
        this.api = api;
        this.pollMillis = pollMillis;
        this.streamMillis = streamMillis;
    }

    @Override
    public List<SandboxResult> run(Map<String, String> files, List<String> stdins) {
        if (stdins.isEmpty()) {
            throw new IllegalArgumentException("At least one stdin is required");
        }
        byte[] payload = runner.payload(files, stdins);
        String env = props.getRailwayEnvironmentId();
        JsonNode created = graphql("create", """
                mutation($input: SandboxCreateInput!) { sandboxCreate(input: $input) { id status } }""",
                Map.of("input", Map.of("environmentId", env, "networkIsolation", "ISOLATED",
                        "idleTimeoutMinutes", 5, "resources", Map.of("cpu", 1, "memoryGB", 1))));
        String id = created.path("sandboxCreate").path("id").asText("");
        if (id.isBlank()) {
            throw new SandboxException("Railway create returned no sandbox id");
        }
        onCreated(id);
        try {
            awaitRunning(id, env);
            JsonNode session = call("session", api, SESSIONS, Map.of(PROJECT_TOKEN, props.getRailwayToken()),
                    MediaType.APPLICATION_JSON, JSON.writeValueAsBytes(Map.of("environmentId", env,
                            "instanceId", id, "kind", "sandbox", "scope", "shell")),
                    HttpMethod.POST, (req, res) -> {
                        checkStatus("session", res.getStatusCode().value());
                        return JSON.readTree(res.getBody());
                    });
            String baseUrl = session.path("baseUrl").asText("");
            String token = session.path("token").asText("");
            if (!baseUrl.startsWith("https://") || token.isBlank()) { // the session token goes to this host
                throw new SandboxException("Railway session answer is invalid");
            }
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(streamMillis);
            Map<String, String> auth = Map.of("Authorization", "Bearer " + token);
            long totalSeconds = props.getTotalSeconds() + 10L;
            call("exec", api, baseUrl + "/http/exec", auth, MediaType.APPLICATION_JSON, JSON.writeValueAsBytes(Map.of(
                    "command", command(), "sessionName", "job", "stdin", true, "wait", false,
                    "timeoutSec", totalSeconds)), HttpMethod.POST, (req, res) -> {
                        checkStatus("exec", res.getStatusCode().value());
                        return null;
                    });
            call("stdin", api, baseUrl + "/http/exec/job/stdin?close=true", auth, MediaType.APPLICATION_OCTET_STREAM,
                    payload, HttpMethod.POST, (req, res) -> {
                        checkStatus("stdin", res.getStatusCode().value());
                        return null;
                    });
            String output = readLogs(baseUrl, token, deadline);
            return runner.parse(output, stdins.size());
        } catch (IOException e) {
            throw new SandboxException("Railway request could not be built (" + e.getClass().getSimpleName() + ")");
        } finally {
            destroy(id, env);
        }
    }

    /** Called once per VM right after creation; no-op in production, a seam for the live test. */
    void onCreated(String id) {
    }

    /** Where the log stream is read from; overridable only so tests can reach a local server. */
    URI logsUri(String baseUrl) {
        return URI.create(baseUrl + "/http/exec/job/logs?follow=true");
    }

    private String command() {
        return "unshare -n setpriv --reuid=10001 --regid=10001 --clear-groups --no-new-privs prlimit --nproc="
                + props.getPidsLimit() + " /usr/bin/python3 -c \"" + runner.command() + "\"";
    }

    private void awaitRunning(String id, String env) {
        long deadline = System.nanoTime() + RUNNING_WAIT_NANOS;
        while (true) {
            String status = graphql("poll", """
                    query($e: String!, $i: String!) { sandbox(environmentId: $e, id: $i) { id status } }""",
                    Map.of("e", env, "i", id)).path("sandbox").path("status").asText("");
            if (status.equals("RUNNING")) {
                return;
            }
            if (!status.equals("CREATING")) {
                throw new SandboxException("Railway sandbox " + id + " is " + status);
            }
            if (System.nanoTime() > deadline) {
                throw new SandboxException("Railway sandbox " + id + " did not start in 60s");
            }
            try {
                Thread.sleep(pollMillis);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new SandboxException("Sandbox execution was interrupted");
            }
        }
    }

    /**
     * Reads the log stream with the JDK client instead of RestClient: RestClient drains the rest of a
     * response before closing it, which blocks while the server keeps the stream open. A watchdog closes
     * the stream (dropping the connection) at the deadline or when the caller is interrupted, so a read
     * that is blocked on a silent server is released too.
     */
    private String readLogs(String baseUrl, String token, long deadline) {
        Thread caller = Thread.currentThread();
        AtomicReference<InputStream> open = new AtomicReference<>();
        ScheduledFuture<?> watchdog = WATCHDOG.scheduleAtFixedRate(() -> {
            if (System.nanoTime() - deadline > 0 || caller.isInterrupted()) {
                closeQuietly(open.get());
            }
        }, 50, 50, TimeUnit.MILLISECONDS);
        try {
            HttpRequest request = HttpRequest.newBuilder(logsUri(baseUrl)).header("Authorization", "Bearer " + token)
                    .timeout(Duration.ofNanos(Math.max(1, deadline - System.nanoTime()))).GET().build();
            HttpResponse<InputStream> response = http.send(request, HttpResponse.BodyHandlers.ofInputStream());
            open.set(response.body());
            try (InputStream body = response.body()) {
                checkStatus("logs", response.statusCode());
                return readOutput(body, deadline);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new SandboxException("Sandbox execution was interrupted");
        } catch (SandboxException e) {
            throw e;
        } catch (IOException | RuntimeException e) { // also what the watchdog's close looks like from the reader
            if (Thread.currentThread().isInterrupted()) {
                throw new SandboxException("Sandbox execution was interrupted");
            }
            if (System.nanoTime() - deadline > 0 || e instanceof HttpTimeoutException) {
                throw new SandboxException("Sandbox output did not finish in time");
            }
            throw new SandboxException("Railway logs failed (" + rootName(e) + ")");
        } finally {
            watchdog.cancel(false);
        }
    }

    private static void closeQuietly(InputStream in) {
        try {
            if (in != null) {
                in.close();
            }
        } catch (IOException | RuntimeException e) {
            // already dropping the connection
        }
    }

    /** Collects stdout until the exit record; counts while streaming so a huge output is never buffered. */
    private String readOutput(InputStream body, long deadline) throws IOException {
        int max = props.getMaxResultBytes();
        StringBuilder out = new StringBuilder();
        Integer exit = null;
        try (MappingIterator<JsonNode> records = JSON.readerFor(JsonNode.class)
                .readValues(new Limited(body, 2L * max + 65_536, deadline))) {
            while (exit == null && records.hasNext()) {
                JsonNode n = records.next();
                String type = n.path("type").asText();
                if (type.equals("stdout")) {
                    out.append(n.path("data").asText());
                    if (out.length() > max) {
                        throw new SandboxException("Sandbox output exceeded " + max + " bytes");
                    }
                } else if (type.equals("exit")) {
                    exit = n.path("exitCode").asInt(-1);
                }
            }
        }
        if (exit == null) {
            throw new SandboxException("Sandbox stream ended without an exit record");
        }
        if (exit != 0) {
            throw new SandboxException("Sandbox command exited with " + exit);
        }
        return out.toString();
    }

    private void destroy(String id, String env) {
        for (int attempt = 1; attempt <= 2; attempt++) {
            try {
                graphql("destroy", """
                        mutation($i: String!, $e: String!) { sandboxDestroy(id: $i, environmentId: $e) { id status } }""",
                        Map.of("i", id, "e", env));
                return;
            } catch (RuntimeException e) {
                LOG.error("Failed to destroy Railway sandbox {} (attempt {}): {}", id, attempt, e.getMessage());
            }
        }
    }

    private JsonNode graphql(String step, String query, Map<String, Object> variables) {
        JsonNode root;
        try {
            root = call(step, api, GRAPHQL, Map.of(PROJECT_TOKEN, props.getRailwayToken()),
                    MediaType.APPLICATION_JSON, JSON.writeValueAsBytes(Map.of("query", query, "variables", variables)),
                    HttpMethod.POST, (req, res) -> {
                        checkStatus(step, res.getStatusCode().value());
                        return JSON.readTree(res.getBody());
                    });
        } catch (IOException e) {
            throw new SandboxException("Railway " + step + " request could not be built");
        }
        if (root.has("errors") || !root.path("data").isObject()) {
            throw new SandboxException("Railway " + step + " answered with errors");
        }
        return root.get("data");
    }

    /** Never put causes, bodies or headers in the message: they can carry tokens or student code. */
    private static <T> T call(String step, RestClient client, String url, Map<String, String> headers,
                              MediaType type, byte[] body, HttpMethod method, RestClient.RequestHeadersSpec.ExchangeFunction<T> f) {
        try {
            RestClient.RequestBodySpec spec = client.method(method).uri(URI.create(url))
                    .headers(h -> headers.forEach(h::set));
            if (body != null) {
                spec.contentType(type).body(body);
            }
            return spec.exchange(f);
        } catch (SandboxException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new SandboxException("Railway " + step + " failed (" + rootName(e) + ")");
        }
    }

    private static void checkStatus(String step, int status) {
        if (status < 200 || status >= 300) {
            throw new SandboxException("Railway " + step + " answered HTTP " + status);
        }
    }

    private static String rootName(Throwable e) {
        while (e.getCause() != null) {
            e = e.getCause();
        }
        return e.getClass().getSimpleName();
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }

    static RestClient client(int readMillis) {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory() {
            @Override
            protected void prepareConnection(HttpURLConnection connection, String httpMethod) throws IOException {
                super.prepareConnection(connection, httpMethod);
                connection.setInstanceFollowRedirects(false); // a redirect must never carry a token to another host
            }
        };
        factory.setConnectTimeout(CONNECT_MS);
        factory.setReadTimeout(readMillis);
        return RestClient.builder().requestFactory(factory).build();
    }

    /** Bounds a stream by size and wall-clock time, and stops at once if the thread is interrupted. */
    private static final class Limited extends FilterInputStream {
        private long left;
        private final long deadline;

        Limited(InputStream in, long limit, long deadline) {
            super(in);
            this.left = limit;
            this.deadline = deadline;
        }

        private void check() {
            if (Thread.currentThread().isInterrupted()) { // keeps the flag for the caller
                throw new SandboxException("Sandbox execution was interrupted");
            }
            if (System.nanoTime() - deadline > 0) {
                throw new SandboxException("Sandbox output did not finish in time");
            }
        }

        @Override
        public int read() throws IOException {
            check();
            int c = super.read();
            if (c >= 0 && --left < 0) {
                throw new SandboxException("Sandbox output is too large");
            }
            return c;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            check();
            int n = super.read(b, off, len);
            if (n > 0 && (left -= n) < 0) {
                throw new SandboxException("Sandbox output is too large");
            }
            return n;
        }
    }
}
