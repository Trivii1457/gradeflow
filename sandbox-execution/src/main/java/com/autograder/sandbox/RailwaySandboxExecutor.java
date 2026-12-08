package com.autograder.sandbox;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.MappingIterator;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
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
    private static final int CONNECT_MS = 10_000;
    private static final int READ_MS = 30_000;
    private static final int LOG_MARGIN_MS = 30_000;

    private final SandboxProperties props;
    private final SandboxRunner runner;
    private final RestClient api;
    private final RestClient logs;
    private final long pollMillis;
    /** Ids of the VMs this instance created; lets the live test check that none is left. */
    final Set<String> created = ConcurrentHashMap.newKeySet();

    @Autowired
    public RailwaySandboxExecutor(SandboxProperties props) {
        this(props, client(READ_MS), client((props.getTotalSeconds() + 10) * 1000 + LOG_MARGIN_MS), 500);
    }

    RailwaySandboxExecutor(SandboxProperties props, RestClient api, RestClient logs, long pollMillis) {
        if (isBlank(props.getRailwayToken())) {
            throw new IllegalStateException("RAILWAY_SANDBOX_TOKEN is required when SANDBOX_PROVIDER=railway");
        }
        if (isBlank(props.getRailwayEnvironmentId())) {
            throw new IllegalStateException("RAILWAY_ENVIRONMENT_ID is required when SANDBOX_PROVIDER=railway");
        }
        this.props = props;
        this.runner = new SandboxRunner(props);
        this.api = api;
        this.logs = logs;
        this.pollMillis = pollMillis;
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
        this.created.add(id);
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
            String output = call("logs", logs, baseUrl + "/http/exec/job/logs?follow=true", auth, null, null,
                    HttpMethod.GET, (req, res) -> {
                        checkStatus("logs", res.getStatusCode().value());
                        return readOutput(res.getBody());
                    });
            return runner.parse(output, stdins.size());
        } catch (IOException e) {
            throw new SandboxException("Railway request could not be built (" + e.getClass().getSimpleName() + ")");
        } finally {
            destroy(id, env);
        }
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

    /** Collects stdout until the exit record; counts while streaming so a huge output is never buffered. */
    private String readOutput(InputStream body) throws IOException {
        int max = props.getMaxResultBytes();
        StringBuilder out = new StringBuilder();
        Integer exit = null;
        try (MappingIterator<JsonNode> records = JSON.readerFor(JsonNode.class)
                .readValues(new Limited(body, 2L * max + 65_536))) {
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
        try {
            graphql("destroy", """
                    mutation($i: String!, $e: String!) { sandboxDestroy(id: $i, environmentId: $e) { id status } }""",
                    Map.of("i", id, "e", env));
        } catch (RuntimeException e) {
            LOG.error("Failed to destroy Railway sandbox {}: {}", id, e.getMessage());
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

    private static RestClient client(int readMillis) {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(CONNECT_MS);
        factory.setReadTimeout(readMillis);
        return RestClient.builder().requestFactory(factory).build();
    }

    private static final class Limited extends FilterInputStream {
        private long left;

        Limited(InputStream in, long limit) {
            super(in);
            this.left = limit;
        }

        @Override
        public int read() throws IOException {
            int c = super.read();
            if (c >= 0 && --left < 0) {
                throw new SandboxException("Sandbox output is too large");
            }
            return c;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            int n = super.read(b, off, len);
            if (n > 0 && (left -= n) < 0) {
                throw new SandboxException("Sandbox output is too large");
            }
            return n;
        }
    }
}
