package com.autograder.sandbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.headerDoesNotExist;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withNoContent;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

class RailwaySandboxExecutorTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String TOKEN = "PROJECT-SECRET";
    private static final String SESSION_TOKEN = "SESSION-SECRET";
    private static final String BASE = "https://ssh.example:2226";
    private static final String GRAPHQL = "https://backboard.railway.com/graphql/v2";
    private static final String SESSIONS = "https://backboard.railway.com/api/v1/shell-sessions";
    private static final Map<String, String> FILES = Map.of("main.py", "print(1)");

    private MockRestServiceServer server;
    private SandboxProperties props;
    private RailwaySandboxExecutor executor;
    private RestClient.Builder builder;
    private HttpServer logsServer;
    private volatile HttpHandler logsHandler;
    private final AtomicReference<com.sun.net.httpserver.Headers> logsHeaders = new AtomicReference<>();
    private final AtomicReference<String> logsBase = new AtomicReference<>();
    private final AtomicLong destroyedAt = new AtomicLong();

    @BeforeEach
    void setUp() {
        builder = RestClient.builder();
        server = MockRestServiceServer.bindTo(builder).build();
        props = new SandboxProperties();
        props.setRailwayToken(TOKEN);
        props.setRailwayEnvironmentId("env-1");
        try {
            logsServer = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
        logsServer.setExecutor(Executors.newCachedThreadPool());
        logsServer.createContext("/", ex -> {
            logsHeaders.set(ex.getRequestHeaders());
            logsHandler.handle(ex);
        });
        logsServer.start();
        executor = executorWith(60_000);
    }

    @AfterEach
    void stopLogsServer() {
        logsServer.stop(0);
    }

    /** Executor whose log stream is read from the local server instead of the session baseUrl. */
    private RailwaySandboxExecutor executorWith(long streamMillis) {
        int port = logsServer.getAddress().getPort();
        return new RailwaySandboxExecutor(props, builder.build(), 1, streamMillis) {
            @Override
            URI logsUri(String baseUrl) {
                logsBase.set(baseUrl);
                return URI.create("http://127.0.0.1:" + port + "/http/exec/job/logs?follow=true");
            }
        };
    }

    @Test
    void createsIsolatedSandboxRunsAndDestroys() {
        AtomicReference<JsonNode> input = new AtomicReference<>();
        server.expect(requestTo(GRAPHQL)).andExpect(method(HttpMethod.POST))
                .andExpect(header("Project-Access-Token", TOKEN)).andExpect(headerDoesNotExist("Authorization"))
                .andExpect(content().string(containsString("sandboxCreate")))
                .andExpect(r -> input.set(body(r).at("/variables/input")))
                .andRespond(gql("{\"sandboxCreate\":{\"id\":\"vm-1\",\"status\":\"CREATING\"}}"));
        expectRunning();
        expectSession();
        server.expect(requestTo(BASE + "/http/exec")).andExpect(header("Authorization", "Bearer " + SESSION_TOKEN))
                .andExpect(headerDoesNotExist("Project-Access-Token"))
                .andRespond(withStatus(HttpStatus.ACCEPTED).body("{}").contentType(MediaType.APPLICATION_JSON));
        server.expect(requestTo(BASE + "/http/exec/job/stdin?close=true"))
                .andExpect(header("Authorization", "Bearer " + SESSION_TOKEN))
                .andExpect(headerDoesNotExist("Project-Access-Token")).andRespond(withNoContent());
        serveLogs(logs(resultJson("hi\n"), 0));
        expectDestroy();

        List<SandboxResult> r = executor.run(FILES, List.of(""));

        assertThat(r).singleElement().satisfies(x -> assertThat(x.stdout()).isEqualTo("hi\n"));
        server.verify();
        assertThat(logsBase.get()).isEqualTo(BASE);
        assertThat(logsHeaders.get().getFirst("Authorization")).isEqualTo("Bearer " + SESSION_TOKEN);
        assertThat(logsHeaders.get().containsKey("Project-Access-Token")).isFalse();
        assertThat(input.get().get("networkIsolation").asText()).isEqualTo("ISOLATED");
        assertThat(input.get().get("idleTimeoutMinutes").asInt()).isEqualTo(5);
        assertThat(input.get().has("variables")).isFalse();
        assertThat(input.get().has("environmentId")).isTrue();
    }

    @Test
    void commandDropsNetworkAndPrivileges() {
        AtomicReference<String> exec = new AtomicReference<>();
        expectUntilSession();
        server.expect(requestTo(BASE + "/http/exec")).andExpect(r -> exec.set(body(r).get("command").asText()))
                .andRespond(withStatus(HttpStatus.ACCEPTED));
        server.expect(requestTo(BASE + "/http/exec/job/stdin?close=true")).andRespond(withNoContent());
        serveLogs(logs(resultJson("x"), 0));
        expectDestroy();

        executor.run(FILES, List.of(""));

        assertThat(exec.get()).contains("unshare -n").contains("--reuid=10001").contains("--no-new-privs")
                .contains("/usr/bin/python3");
    }

    @Test
    void destroysSandboxWhenExecutionFails() {
        expectUntilSession();
        server.expect(requestTo(BASE + "/http/exec")).andRespond(withStatus(HttpStatus.BAD_GATEWAY).body("BODY-LEAK"));
        expectDestroy();

        assertThatThrownBy(() -> executor.run(FILES, List.of("")))
                .isInstanceOf(SandboxException.class).hasMessageContaining("502")
                .satisfies(e -> assertSafe(e));
        server.verify();
    }

    @Test
    void missingExitRecordIsAnInfrastructureError() {
        expectRunToLogs(logsWithoutExit());
        expectDestroy();

        assertThatThrownBy(() -> executor.run(FILES, List.of("")))
                .isInstanceOf(SandboxException.class).hasMessageContaining("exit");
        server.verify();
    }

    @Test
    void nonZeroExitIsAnInfrastructureError() {
        expectRunToLogs(logs(resultJson("x"), 137));
        expectDestroy();

        assertThatThrownBy(() -> executor.run(FILES, List.of("")))
                .isInstanceOf(SandboxException.class).hasMessageContaining("137");
        server.verify();
    }

    @Test
    void oversizedOutputIsAnInfrastructureError() {
        props.setMaxResultBytes(10);
        expectRunToLogs(logs(resultJson("x"), 0));
        expectDestroy();

        assertThatThrownBy(() -> executor.run(FILES, List.of("")))
                .isInstanceOf(SandboxException.class).hasMessageContaining("exceeded");
        server.verify();
    }

    @Test
    void graphqlErrorsBecomeSandboxException() {
        server.expect(requestTo(GRAPHQL)).andRespond(withSuccess(
                "{\"errors\":[{\"message\":\"bad " + TOKEN + "\"}],\"data\":null}", MediaType.APPLICATION_JSON));

        assertThatThrownBy(() -> executor.run(FILES, List.of("")))
                .isInstanceOf(SandboxException.class).satisfies(e -> assertSafe(e));
        server.verify();
    }

    @Test
    void destroysSandboxThatNeverRuns() {
        expectCreate();
        server.expect(requestTo(GRAPHQL)).andExpect(content().string(containsString("sandbox(")))
                .andRespond(gql("{\"sandbox\":{\"id\":\"vm-1\",\"status\":\"FAILED\"}}"));
        expectDestroy();

        assertThatThrownBy(() -> executor.run(FILES, List.of("")))
                .isInstanceOf(SandboxException.class).hasMessageContaining("FAILED").hasMessageContaining("vm-1");
        server.verify();
    }

    @Test
    void failureToDestroyDoesNotChangeTheResult() {
        expectRunToLogs(logs(resultJson("ok"), 0));
        for (int i = 0; i < 2; i++) { // one retry
            server.expect(requestTo(GRAPHQL)).andExpect(content().string(containsString("sandboxDestroy")))
                    .andRespond(withStatus(HttpStatus.INTERNAL_SERVER_ERROR));
        }

        assertThat(executor.run(FILES, List.of(""))).hasSize(1);
        server.verify();
    }

    @Test
    void destroyIsRetriedOnce() {
        expectRunToLogs(logs(resultJson("ok"), 0));
        server.expect(requestTo(GRAPHQL)).andExpect(content().string(containsString("sandboxDestroy")))
                .andRespond(withStatus(HttpStatus.INTERNAL_SERVER_ERROR));
        expectDestroy();

        assertThat(executor.run(FILES, List.of(""))).hasSize(1);
        server.verify();
    }

    @Test
    void waitsWhileCreatingThenRuns() {
        expectCreate();
        server.expect(requestTo(GRAPHQL)).andExpect(content().string(containsString("sandbox(")))
                .andRespond(gql("{\"sandbox\":{\"id\":\"vm-1\",\"status\":\"CREATING\"}}"));
        expectRunning();
        expectSession();
        server.expect(requestTo(BASE + "/http/exec")).andRespond(withStatus(HttpStatus.ACCEPTED));
        server.expect(requestTo(BASE + "/http/exec/job/stdin?close=true")).andRespond(withNoContent());
        serveLogs(logs(resultJson("ok"), 0));
        expectDestroy();

        assertThat(executor.run(FILES, List.of(""))).hasSize(1);
        server.verify();
    }

    @Test
    void parseFailureDestroysTheSandbox() {
        expectRunToLogs(logs("this is not json", 0));
        expectDestroy();

        assertThatThrownBy(() -> executor.run(FILES, List.of(""))).isInstanceOf(SandboxException.class);
        server.verify();
    }

    @Test
    void nonHttpsBaseUrlIsRejectedAndSandboxDestroyed() {
        expectCreate();
        expectRunning();
        server.expect(requestTo(SESSIONS)).andRespond(withSuccess(
                "{\"baseUrl\":\"http://ssh.example\",\"token\":\"" + SESSION_TOKEN + "\"}",
                MediaType.APPLICATION_JSON));
        expectDestroy();

        assertThatThrownBy(() -> executor.run(FILES, List.of(""))).isInstanceOf(SandboxException.class);
        server.verify();
    }

    @Test
    void interruptWhilePollingFailsDestroysAndKeepsTheFlag() {
        expectCreate();
        server.expect(requestTo(GRAPHQL)).andExpect(content().string(containsString("sandbox(")))
                .andRespond(gql("{\"sandbox\":{\"id\":\"vm-1\",\"status\":\"CREATING\"}}"));
        expectDestroy();

        Thread.currentThread().interrupt();
        try {
            assertThatThrownBy(() -> executor.run(FILES, List.of(""))).isInstanceOf(SandboxException.class);
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        } finally {
            Thread.interrupted();
        }
        server.verify();
    }

    // Streams over a real socket: aborting must drop the connection without reading the rest.

    private static final String PREFIX = "{\"type\":\"stdout\",\"data\":\"";

    @Test
    @Timeout(10)
    void trickleStreamAbortsAtTheDeadlineAndDestroysAtOnce() {
        executor = executorWith(500);
        logsHandler = trickle(PREFIX);
        assertAbortsPromptly("in time", 1500);
    }

    @Test
    @Timeout(10)
    void silentServerAbortsAtTheDeadlineAndDestroysAtOnce() {
        executor = executorWith(500);
        logsHandler = ex -> {
            ex.sendResponseHeaders(200, 0);
            ex.getResponseBody().flush();
            sleepQuietly(8000);
        };
        assertAbortsPromptly("in time", 1500);
    }

    @Test
    @Timeout(10)
    void oversizedOutputThenEndlessStreamAbortsAtOnce() {
        props.setMaxResultBytes(10);
        logsHandler = trickle("{\"type\":\"stdout\",\"data\":\"AAAAAAAAAAAAAAAAAAAA\"}\n");
        assertAbortsPromptly("exceeded", 1500);
    }

    @Test
    @Timeout(10)
    void interruptDuringTheStreamAbortsAtOnceAndKeepsTheFlag() {
        logsHandler = trickle(PREFIX);
        assertInterruptAborts();
    }

    @Test
    @Timeout(10)
    void interruptWhileTheServerIsSilentAbortsAtOnceAndKeepsTheFlag() {
        logsHandler = ex -> {
            ex.sendResponseHeaders(200, 0);
            ex.getResponseBody().flush();
            sleepQuietly(8000);
        };
        assertInterruptAborts();
    }

    private void assertInterruptAborts() {
        Thread caller = Thread.currentThread();
        new Thread(() -> {
            sleepQuietly(300);
            caller.interrupt();
        }).start();
        try {
            assertAbortsPromptly("interrupted", 1500);
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        } finally {
            Thread.interrupted();
        }
    }

    private void assertAbortsPromptly(String message, long maxMillis) {
        expectUntilSession();
        server.expect(requestTo(BASE + "/http/exec")).andRespond(withStatus(HttpStatus.ACCEPTED));
        server.expect(requestTo(BASE + "/http/exec/job/stdin?close=true")).andRespond(withNoContent());
        expectDestroy();

        long start = System.nanoTime();
        assertThatThrownBy(() -> executor.run(FILES, List.of(""))).isInstanceOf(SandboxException.class)
                .hasMessageContaining(message);
        assertThat((System.nanoTime() - start) / 1_000_000).as("total ms").isLessThan(maxMillis);
        assertThat((destroyedAt.get() - start) / 1_000_000).as("ms until destroy").isLessThan(maxMillis);
        server.verify();
    }

    private static HttpHandler trickle(String prefix) {
        return ex -> {
            ex.sendResponseHeaders(200, 0);
            try (OutputStream out = ex.getResponseBody()) {
                out.write(prefix.getBytes(StandardCharsets.UTF_8));
                while (true) {
                    out.write('a');
                    out.flush();
                    Thread.sleep(20);
                }
            } catch (java.io.IOException | InterruptedException e) {
                // the client dropped the connection: what the test wants
            }
        };
    }

    private static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    // --- helpers

    private void expectRunToLogs(String logsBody) {
        expectUntilSession();
        server.expect(requestTo(BASE + "/http/exec")).andRespond(withStatus(HttpStatus.ACCEPTED));
        server.expect(requestTo(BASE + "/http/exec/job/stdin?close=true")).andRespond(withNoContent());
        serveLogs(logsBody);
    }

    private void serveLogs(String body) {
        logsHandler = ex -> {
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, bytes.length);
            try (OutputStream out = ex.getResponseBody()) {
                out.write(bytes);
            }
        };
    }

    private void expectUntilSession() {
        expectCreate();
        expectRunning();
        expectSession();
    }

    private void expectCreate() {
        server.expect(requestTo(GRAPHQL)).andExpect(content().string(containsString("sandboxCreate")))
                .andRespond(gql("{\"sandboxCreate\":{\"id\":\"vm-1\",\"status\":\"CREATING\"}}"));
    }

    private void expectRunning() {
        server.expect(requestTo(GRAPHQL)).andExpect(content().string(containsString("sandbox(")))
                .andRespond(gql("{\"sandbox\":{\"id\":\"vm-1\",\"status\":\"RUNNING\"}}"));
    }

    private void expectSession() {
        server.expect(requestTo(SESSIONS)).andExpect(header("Project-Access-Token", TOKEN))
                .andExpect(r -> assertThat(body(r).get("instanceId").asText()).isEqualTo("vm-1"))
                .andRespond(withSuccess("{\"baseUrl\":\"" + BASE + "\",\"token\":\"" + SESSION_TOKEN + "\"}",
                        MediaType.APPLICATION_JSON));
    }

    private void expectDestroy() {
        server.expect(requestTo(GRAPHQL)).andExpect(content().string(containsString("sandboxDestroy")))
                .andExpect(r -> destroyedAt.set(System.nanoTime()))
                .andExpect(r -> assertThat(body(r).at("/variables/i").asText()).isEqualTo("vm-1"))
                .andRespond(gql("{\"sandboxDestroy\":{\"id\":\"vm-1\",\"status\":\"RUNNING\"}}"));
    }

    private static org.springframework.test.web.client.ResponseCreator gql(String data) {
        return withSuccess("{\"data\":" + data + "}", MediaType.APPLICATION_JSON);
    }

    private static JsonNode body(org.springframework.http.client.ClientHttpRequest r) {
        try {
            return JSON.readTree(((org.springframework.mock.http.client.MockClientHttpRequest) r).getBodyAsBytes());
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static String resultJson(String stdout) {
        String b64 = Base64.getEncoder().encodeToString(stdout.getBytes(StandardCharsets.UTF_8));
        return "[{\"exitCode\":0,\"stdout\":\"" + b64 + "\",\"stderr\":\"\",\"durationMs\":1,\"timedOut\":false}]";
    }

    private static String logs(String stdout, int exitCode) {
        return record("stdout", stdout) + "\n{\"type\":\"exit\",\"exitCode\":" + exitCode + "}\n";
    }

    private static String logsWithoutExit() {
        return record("stdout", resultJson("x")) + "\n";
    }

    private static String record(String type, String data) {
        try {
            return JSON.writeValueAsString(new java.util.LinkedHashMap<>(Map.of("type", type, "data", data)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static void assertSafe(Throwable e) {
        List<String> texts = new ArrayList<>();
        for (Throwable t = e; t != null; t = t.getCause()) {
            texts.add(String.valueOf(t.getMessage()));
        }
        assertThat(String.join("|", texts)).doesNotContain(TOKEN).doesNotContain(SESSION_TOKEN)
                .doesNotContain("BODY-LEAK");
    }
}
