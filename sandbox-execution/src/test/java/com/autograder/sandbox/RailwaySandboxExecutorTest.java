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
import org.junit.jupiter.api.BeforeEach;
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

    @BeforeEach
    void setUp() {
        RestClient.Builder builder = RestClient.builder();
        server = MockRestServiceServer.bindTo(builder).build();
        props = new SandboxProperties();
        props.setRailwayToken(TOKEN);
        props.setRailwayEnvironmentId("env-1");
        executor = new RailwaySandboxExecutor(props, builder.build(), builder.build(), 1);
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
        server.expect(requestTo(BASE + "/http/exec/job/logs?follow=true"))
                .andExpect(header("Authorization", "Bearer " + SESSION_TOKEN))
                .andExpect(headerDoesNotExist("Project-Access-Token"))
                .andRespond(withSuccess(logs(resultJson("hi\n"), 0), MediaType.TEXT_PLAIN));
        expectDestroy();

        List<SandboxResult> r = executor.run(FILES, List.of(""));

        assertThat(r).singleElement().satisfies(x -> assertThat(x.stdout()).isEqualTo("hi\n"));
        server.verify();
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
        server.expect(requestTo(BASE + "/http/exec/job/logs?follow=true"))
                .andRespond(withSuccess(logs(resultJson("x"), 0), MediaType.TEXT_PLAIN));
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
        server.expect(requestTo(GRAPHQL)).andExpect(content().string(containsString("sandboxDestroy")))
                .andRespond(withStatus(HttpStatus.INTERNAL_SERVER_ERROR));

        assertThat(executor.run(FILES, List.of(""))).hasSize(1);
        server.verify();
    }

    @Test
    void emptyStdinsIsRejectedBeforeCreatingAnything() {
        assertThatThrownBy(() -> executor.run(FILES, List.of())).isInstanceOf(IllegalArgumentException.class);
        server.verify();
    }

    // --- helpers

    private void expectRunToLogs(String logsBody) {
        expectUntilSession();
        server.expect(requestTo(BASE + "/http/exec")).andRespond(withStatus(HttpStatus.ACCEPTED));
        server.expect(requestTo(BASE + "/http/exec/job/stdin?close=true")).andRespond(withNoContent());
        server.expect(requestTo(BASE + "/http/exec/job/logs?follow=true"))
                .andRespond(withSuccess(logsBody, MediaType.TEXT_PLAIN));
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
