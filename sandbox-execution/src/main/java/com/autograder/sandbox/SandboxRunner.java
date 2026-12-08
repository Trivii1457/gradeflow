package com.autograder.sandbox;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;

/**
 * Host side of {@code runner.py}: builds its command and JSON job and parses its answer. Knows
 * nothing about Docker, so any other host (e.g. a VM) can reuse it.
 */
public class SandboxRunner {

    private static final ObjectMapper JSON = new ObjectMapper();
    private final SandboxProperties props;

    public SandboxRunner(SandboxProperties props) {
        this.props = props;
    }

    /** Python code for {@code python -c}; base64 avoids quoting problems in any shell. */
    public String command() {
        try (var in = SandboxRunner.class.getResourceAsStream("/runner.py")) {
            return "import base64;exec(base64.b64decode('"
                    + Base64.getEncoder().encodeToString(in.readAllBytes()) + "'))";
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public byte[] payload(Map<String, String> files, List<String> stdins) {
        try {
            return JSON.writeValueAsBytes(Map.of("files", files, "stdins", stdins,
                    "testSeconds", props.getTestSeconds(), "totalSeconds", props.getTotalSeconds()));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** @throws SandboxException if the output is not a JSON list of exactly {@code expected} results */
    public List<SandboxResult> parse(String json, int expected) {
        try {
            JsonNode root = JSON.readTree(json);
            if (root == null || !root.isArray()) {
                throw new SandboxException("Sandbox output is not a result list");
            }
            if (root.size() != expected) {
                throw new SandboxException("Sandbox returned " + root.size() + " results for " + expected + " inputs");
            }
            List<SandboxResult> results = new ArrayList<>();
            for (JsonNode n : root) {
                results.add(new SandboxResult(n.get("exitCode").intValue(), decode(n.get("stdout")),
                        decode(n.get("stderr")), n.get("durationMs").longValue(), n.get("timedOut").booleanValue()));
            }
            return results;
        } catch (IOException | RuntimeException e) {
            if (e instanceof SandboxException se) {
                throw se;
            }
            throw new SandboxException("Sandbox output is invalid", e);
        }
    }

    // Malformed UTF-8 becomes U+FFFD; NUL is not storable in Postgres text.
    private static String decode(JsonNode base64) {
        return new String(Base64.getDecoder().decode(base64.textValue()), StandardCharsets.UTF_8)
                .replace("\u0000", "");
    }
}
