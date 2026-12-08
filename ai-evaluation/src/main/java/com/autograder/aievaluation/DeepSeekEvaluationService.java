package com.autograder.aievaluation;

import com.autograder.shared.contracts.AiEvaluationPort;
import com.autograder.shared.contracts.AiReview;
import com.autograder.shared.contracts.Annotation;
import com.autograder.shared.contracts.Criterion;
import com.autograder.shared.contracts.RubricScore;
import com.autograder.shared.contracts.TestResult;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

/**
 * Rubric review through DeepSeek's OpenAI-compatible API. Nothing the model returns is trusted:
 * every score and annotation is checked against the rubric and the source, and any unusable answer
 * is an {@link AiEvaluationException}. Messages never carry the key, response bodies or student code.
 */
@Service
public class DeepSeekEvaluationService implements AiEvaluationPort {

    private static final int MAX_ANNOTATIONS = 10;
    private static final int MAX_TEST_TEXT = 2000;
    private static final Set<String> CATEGORIES = Set.of("PERFORMANCE", "STYLE", "LOGIC_ERROR", "SECURITY");

    private static final Set<String> KNOWN_FINISH =
            Set.of("length", "content_filter", "insufficient_system_resource", "tool_calls");

    private final RestClient client;
    private final ObjectMapper json;
    private final String apiKey;
    private final String model;
    private final String endpoint;
    private final String systemPrompt;

    @Autowired
    public DeepSeekEvaluationService(ObjectMapper json,
                                     @Value("${ai.deepseek.api-key}") String apiKey,
                                     @Value("${ai.deepseek.model}") String model,
                                     @Value("${ai.deepseek.base-url}") String baseUrl) {
        this(RestClient.builder().requestFactory(timeouts()).build(), json, apiKey, model, baseUrl);
    }

    DeepSeekEvaluationService(RestClient client, ObjectMapper json, String apiKey, String model, String baseUrl) {
        if (apiKey == null || apiKey.isBlank()) {
            throw new IllegalStateException("DEEPSEEK_API_KEY must be set to a non-blank value");
        }
        this.client = client;
        this.json = json;
        this.apiKey = apiKey.strip();
        this.model = model;
        this.endpoint = baseUrl.replaceAll("/+$", "") + "/chat/completions";
        try {
            this.systemPrompt = new ClassPathResource("review-prompt.txt").getContentAsString(StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static SimpleClientHttpRequestFactory timeouts() {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(10_000);
        factory.setReadTimeout(120_000);
        return factory;
    }

    @Override
    public AiReview review(String statement, Map<String, String> files, List<Criterion> rubric,
                           List<TestResult> tests) {
        try {
            JsonNode answer = parse(complete(userMessage(statement, files, rubric, tests)));
            return new AiReview(scores(answer.get("rubricScores"), rubric),
                    annotations(answer.get("annotations"), files), model);
        } catch (AiEvaluationException e) {
            throw e;
        } catch (RuntimeException e) {
            // fixed message, no cause: the original could quote student code
            throw new AiEvaluationException("Unexpected failure during the DeepSeek review");
        }
    }

    private String userMessage(String statement, Map<String, String> files, List<Criterion> rubric,
                               List<TestResult> tests) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("statement", statement);
        payload.put("rubric", rubric.stream()
                .map(c -> Map.of("name", c.name(), "description", c.description() == null ? "" : c.description(),
                        "max", c.maxScore())).toList());
        Map<String, String> numbered = new LinkedHashMap<>();
        files.forEach((name, source) -> {
            List<String> lines = source.lines().toList();
            StringBuilder out = new StringBuilder();
            for (int i = 0; i < lines.size(); i++) {
                out.append(i == 0 ? "" : "\n").append(i + 1).append(": ").append(lines.get(i));
            }
            numbered.put(name, out.toString());
        });
        payload.put("files", numbered);
        payload.put("tests", tests.stream().map(DeepSeekEvaluationService::testView).toList());
        try {
            return json.writeValueAsString(payload);
        } catch (JsonProcessingException e) {
            throw new AiEvaluationException("Could not build the review request");
        }
    }

    private static Map<String, Object> testView(TestResult t) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("name", t.name());
        view.put("passed", t.passed());
        view.put("timedOut", t.timedOut());
        if (!t.hidden()) {
            view.put("exitCode", t.exitCode());
            view.put("stdin", cap(t.stdin()));
            view.put("expectedOutput", cap(t.expectedOutput()));
            view.put("stdout", cap(t.stdout()));
            view.put("stderr", cap(t.stderr()));
        }
        return view;
    }

    private static String cap(String text) {
        if (text == null) {
            return "";
        }
        if (text.length() <= MAX_TEST_TEXT) {
            return text;
        }
        int end = Character.isHighSurrogate(text.charAt(MAX_TEST_TEXT - 1)) ? MAX_TEST_TEXT - 1 : MAX_TEST_TEXT;
        return text.substring(0, end) + "...[truncated]";
    }

    /** Returns the message content of a finished completion. */
    private String complete(String userMessage) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", model);
        body.put("messages", List.of(Map.of("role", "system", "content", systemPrompt),
                Map.of("role", "user", "content", userMessage)));
        body.put("response_format", Map.of("type", "json_object"));
        body.put("thinking", Map.of("type", "disabled"));
        body.put("temperature", 0);
        body.put("max_tokens", 4000);
        JsonNode response;
        try {
            response = client.post().uri(endpoint).header("Authorization", "Bearer " + apiKey)
                    .body(body).retrieve().body(JsonNode.class);
        } catch (RestClientResponseException e) {
            // status only: DeepSeek's error body can quote part of the key
            throw new AiEvaluationException("DeepSeek returned HTTP " + e.getStatusCode().value());
        } catch (RestClientException e) {
            throw new AiEvaluationException("DeepSeek unreachable or unreadable response: " + e.getClass().getSimpleName());
        }
        JsonNode choice = response == null ? null : response.path("choices").path(0);
        if (choice == null || choice.isMissingNode()) {
            throw new AiEvaluationException("DeepSeek response has no choices");
        }
        if (!"stop".equals(choice.path("finish_reason").asText())) {
            String reason = choice.path("finish_reason").asText("");
            throw new AiEvaluationException("DeepSeek did not finish normally: finish_reason="
                    + (KNOWN_FINISH.contains(reason) ? reason : "unknown"));
        }
        JsonNode content = choice.path("message").path("content");
        if (!content.isTextual() || content.asText().isBlank()) {
            throw new AiEvaluationException("DeepSeek returned blank content");
        }
        return content.asText();
    }

    private JsonNode parse(String content) {
        try {
            JsonNode node = json.readTree(content);
            if (node != null && node.isObject()) {
                return node;
            }
        } catch (JsonProcessingException e) {
            // falls through to the same message; the parser message would quote the content
        }
        throw new AiEvaluationException("DeepSeek content is not the expected JSON object");
    }

    private List<RubricScore> scores(JsonNode scores, List<Criterion> rubric) {
        if (scores == null || !scores.isArray()) {
            throw new AiEvaluationException("DeepSeek answer has no rubricScores array");
        }
        Map<String, JsonNode> byName = new LinkedHashMap<>();
        for (JsonNode item : scores) {
            JsonNode name = item.path("criterion");
            if (!name.isTextual() || byName.put(normalize(name.asText()), item) != null) {
                throw new AiEvaluationException("DeepSeek scored a criterion twice or without a name");
            }
        }
        if (byName.size() != rubric.size()) {
            throw new AiEvaluationException("DeepSeek scored " + byName.size() + " of " + rubric.size() + " criteria");
        }
        List<RubricScore> result = new ArrayList<>();
        for (Criterion criterion : rubric) {
            JsonNode item = byName.get(normalize(criterion.name()));
            if (item == null) {
                throw new AiEvaluationException("DeepSeek skipped or renamed a rubric criterion");
            }
            JsonNode score = item.path("score");
            if (!score.isNumber() || score.asDouble() < 0 || score.asDouble() > criterion.maxScore()) {
                throw new AiEvaluationException("DeepSeek score is missing or outside 0.." + criterion.maxScore());
            }
            result.add(new RubricScore(criterion.name(), score.asDouble(), criterion.maxScore(),
                    text(item.get("comment"))));
        }
        return result;
    }

    private List<Annotation> annotations(JsonNode items, Map<String, String> files) {
        List<Annotation> result = new ArrayList<>();
        if (items == null || !items.isArray()) {
            return result;
        }
        for (JsonNode item : items) {
            Annotation a = annotation(item, files);
            if (a != null) {
                result.add(a);
                if (result.size() == MAX_ANNOTATIONS) {
                    break;
                }
            }
        }
        return result;
    }

    /** Returns null when the annotation does not point at a real line of a real file. */
    private Annotation annotation(JsonNode item, Map<String, String> files) {
        String file = item.path("file").asText(null);
        String source = file == null ? null : files.get(file);
        JsonNode line = item.path("line");
        String category = item.path("category").asText("");
        String snippet = text(item.get("snippet")).trim();
        if (source == null || !line.isInt() || !CATEGORIES.contains(category) || snippet.isEmpty()) {
            return null;
        }
        List<String> lines = source.lines().toList();
        if (line.asInt() < 1 || line.asInt() > lines.size() || !lines.get(line.asInt() - 1).trim().contains(snippet)) {
            return null;
        }
        return new Annotation(file, line.asInt(), category, snippet, text(item.get("suggestion")));
    }

    private static String normalize(String name) {
        return name.strip().toLowerCase(Locale.ROOT);
    }

    /** Missing or non-text becomes ""; NUL and unpaired surrogates are removed because JSONB rejects them. */
    private static String text(JsonNode node) {
        if (node == null || !node.isTextual()) {
            return "";
        }
        String s = node.asText();
        StringBuilder out = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (Character.isHighSurrogate(c) && i + 1 < s.length() && Character.isLowSurrogate(s.charAt(i + 1))) {
                out.append(c).append(s.charAt(++i));
            } else if (c != 0 && !Character.isSurrogate(c)) {
                out.append(c);
            }
        }
        return out.toString();
    }
}
