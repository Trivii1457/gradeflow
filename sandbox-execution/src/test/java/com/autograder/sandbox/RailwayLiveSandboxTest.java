package com.autograder.sandbox;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

/** Same behavior cases as Docker, against real Railway VMs. Needs both variables in the environment. */
@EnabledIfEnvironmentVariable(named = "RAILWAY_SANDBOX_TOKEN", matches = ".+")
@EnabledIfEnvironmentVariable(named = "RAILWAY_ENVIRONMENT_ID", matches = ".+")
class RailwayLiveSandboxTest extends AbstractSandboxExecutorTest {

    @Override
    SandboxExecutor create(SandboxProperties props) {
        props.setRailwayToken(System.getenv("RAILWAY_SANDBOX_TOKEN"));
        props.setRailwayEnvironmentId(System.getenv("RAILWAY_ENVIRONMENT_ID"));
        RailwaySandboxExecutor e = new RailwaySandboxExecutor(props);
        TRACKED.add(e); // its created ids are the only VMs we judge; others' are ignored
        return e;
    }

    private static final List<RailwaySandboxExecutor> TRACKED = new java.util.concurrent.CopyOnWriteArrayList<>();

    @AfterAll
    static void noSandboxOfOursIsLeftAlive() throws Exception {
        Set<String> created = new java.util.HashSet<>();
        TRACKED.forEach(e -> created.addAll(e.created));
        long deadline = System.nanoTime() + 30_000_000_000L;
        List<String> alive;
        do {
            alive = aliveAmong(created);
            if (alive.isEmpty()) {
                return;
            }
            Thread.sleep(2000);
        } while (System.nanoTime() < deadline);
        assertThat(alive).as("sandboxes created by this test and not destroyed").isEmpty();
    }

    private static List<String> aliveAmong(Set<String> ids) throws Exception {
        String query = "query($e: String!) { sandboxes(environmentId: $e, first: 50) { edges { node { id status } } } }";
        ObjectMapper json = new ObjectMapper();
        String body = json.writeValueAsString(Map.of("query", query,
                "variables", Map.of("e", System.getenv("RAILWAY_ENVIRONMENT_ID"))));
        HttpResponse<String> res = HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(URI.create(RailwaySandboxExecutor.GRAPHQL))
                        .header("Project-Access-Token", System.getenv("RAILWAY_SANDBOX_TOKEN"))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(body)).build(),
                HttpResponse.BodyHandlers.ofString());
        List<String> alive = new java.util.ArrayList<>();
        for (JsonNode edge : json.readTree(res.body()).at("/data/sandboxes/edges")) {
            JsonNode n = edge.get("node");
            if (ids.contains(n.get("id").asText()) && !n.get("status").asText().equals("DESTROYED")) {
                alive.add(n.get("id").asText());
            }
        }
        return alive;
    }
}
