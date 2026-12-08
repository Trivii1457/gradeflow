package com.autograder.sandbox;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

/** Same behavior cases as Docker, against real Railway VMs. Needs both variables in the environment. */
@EnabledIfEnvironmentVariable(named = "RAILWAY_SANDBOX_TOKEN", matches = ".+")
@EnabledIfEnvironmentVariable(named = "RAILWAY_ENVIRONMENT_ID", matches = ".+")
class RailwayLiveSandboxTest extends AbstractSandboxExecutorTest {

    /** Ids of the VMs this class created; VMs of other users are never looked at. */
    private static final Set<String> CREATED = ConcurrentHashMap.newKeySet();
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newHttpClient();

    @Override
    SandboxExecutor create(SandboxProperties props) {
        props.setRailwayToken(System.getenv("RAILWAY_SANDBOX_TOKEN"));
        props.setRailwayEnvironmentId(System.getenv("RAILWAY_ENVIRONMENT_ID"));
        return new RailwaySandboxExecutor(props) {
            @Override
            void onCreated(String id) {
                CREATED.add(id);
            }
        };
    }

    @AfterAll
    static void everySandboxOfOursIsDestroyed() throws Exception {
        assertThat(CREATED).as("no sandbox was recorded, the leak check would prove nothing").isNotEmpty();
        long deadline = System.nanoTime() + 30_000_000_000L;
        List<String> notDestroyed;
        do {
            notDestroyed = new ArrayList<>();
            for (String id : CREATED) {
                if (!"DESTROYED".equals(status(id))) {
                    notDestroyed.add(id);
                }
            }
            if (notDestroyed.isEmpty()) {
                return;
            }
            Thread.sleep(2000);
        } while (System.nanoTime() < deadline);
        assertThat(notDestroyed).as("sandboxes created by this test and not DESTROYED after 30 s").isEmpty();
    }

    private static String status(String id) throws Exception {
        String body = JSON.writeValueAsString(Map.of(
                "query", "query($e: String!, $i: String!) { sandbox(environmentId: $e, id: $i) { id status } }",
                "variables", Map.of("e", System.getenv("RAILWAY_ENVIRONMENT_ID"), "i", id)));
        HttpResponse<String> res = HTTP.send(HttpRequest.newBuilder(URI.create(RailwaySandboxExecutor.GRAPHQL))
                .timeout(Duration.ofSeconds(15))
                .header("Project-Access-Token", System.getenv("RAILWAY_SANDBOX_TOKEN"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
        JsonNode node = JSON.readTree(res.body());
        return node.at("/data/sandbox/status").asText("unknown");
    }
}
