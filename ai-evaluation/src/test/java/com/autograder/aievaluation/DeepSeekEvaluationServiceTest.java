package com.autograder.aievaluation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import com.autograder.shared.contracts.AiReview;
import com.autograder.shared.contracts.Criterion;
import com.autograder.shared.contracts.TestResult;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.Map;
import org.assertj.core.groups.Tuple;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.mock.http.client.MockClientHttpRequest;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.test.web.client.RequestMatcher;
import org.springframework.test.web.client.ResponseCreator;
import org.springframework.web.client.RestClient;

class DeepSeekEvaluationServiceTest {

    static final String KEY = "sk-super-secret-key";
    static final String URL = "https://api.test/chat/completions";
    static final String SOURCE = "n = int(input())\nfor i in range(n+1):\n    print(i)\n";
    static final Map<String, String> FILES = Map.of("main.py", SOURCE);
    static final List<Criterion> RUBRIC = List.of(
            new Criterion("Correctness", "Does it work", 5), new Criterion("Style", "Readable", 3));
    static final ObjectMapper JSON = new ObjectMapper();

    MockRestServiceServer server;
    DeepSeekEvaluationService service;
    String requestBody;

    @BeforeEach
    void setUp() {
        RestClient.Builder builder = RestClient.builder();
        server = MockRestServiceServer.bindTo(builder).build();
        service = new DeepSeekEvaluationService(builder.build(), JSON, KEY, "deepseek-flash", "https://api.test");
    }

    @Test
    void sendsJsonModeModelAndBearerKey() {
        server.expect(requestTo(URL)).andExpect(method(HttpMethod.POST))
                .andExpect(header("Authorization", "Bearer " + KEY))
                .andExpect(jsonPath("$.model").value("deepseek-flash"))
                .andExpect(jsonPath("$.response_format.type").value("json_object"))
                .andExpect(jsonPath("$.thinking.type").value("disabled"))
                .andExpect(jsonPath("$.temperature").value(0))
                .andExpect(jsonPath("$.max_tokens").value(4000))
                .andExpect(jsonPath("$.messages[0].role").value("system"))
                .andExpect(jsonPath("$.messages[1].role").value("user"))
                .andRespond(ok(valid()));
        service.review("Print numbers", FILES, RUBRIC, List.of());
        server.verify();
    }

    @Test
    void mapsValidResponse() {
        server.expect(requestTo(URL)).andRespond(ok("""
                {"rubricScores":[{"criterion":"Correctness","score":2.5,"comment":"Off by one"},
                                 {"criterion":"Style","score":3,"comment":"Clean"}],
                 "annotations":[{"file":"main.py","line":2,"category":"LOGIC_ERROR",
                                 "snippet":"for i in range(n+1):","suggestion":"Revisa el rango"}]}"""));
        AiReview review = service.review("Print numbers", FILES, RUBRIC, List.of());

        assertThat(review.model()).isEqualTo("deepseek-flash");
        assertThat(review.rubric()).extracting("criterion", "score", "max", "comment")
                .containsExactly(Tuple.tuple("Correctness", 2.5, 5, "Off by one"),
                        Tuple.tuple("Style", 3.0, 3, "Clean"));
        assertThat(review.annotations()).extracting("file", "line", "category", "snippet", "suggestion")
                .containsExactly(Tuple.tuple(
                        "main.py", 2, "LOGIC_ERROR", "for i in range(n+1):", "Revisa el rango"));
    }

    @Test
    void matchesCriteriaIgnoringCaseAndSpacesAndKeepsRubricOrder() {
        server.expect(requestTo(URL)).andRespond(ok("""
                {"rubricScores":[{"criterion":" style ","score":1,"comment":"c"},
                                 {"criterion":"CORRECTNESS","score":2,"comment":"d"}]}"""));
        AiReview review = service.review("s", FILES, RUBRIC, List.of());
        assertThat(review.rubric()).extracting("criterion").containsExactly("Correctness", "Style");
        assertThat(review.rubric()).extracting("score").containsExactly(2.0, 1.0);
        assertThat(review.annotations()).isEmpty();
    }

    @Test
    void missingCommentAndSuggestionBecomeEmpty() {
        server.expect(requestTo(URL)).andRespond(ok("""
                {"rubricScores":[{"criterion":"Correctness","score":1},{"criterion":"Style","score":1}],
                 "annotations":[{"file":"main.py","line":3,"category":"STYLE","snippet":"print(i)"}]}"""));
        AiReview review = service.review("s", FILES, RUBRIC, List.of());
        assertThat(review.rubric()).extracting("comment").containsOnly("");
        assertThat(review.annotations()).extracting("suggestion").containsExactly("");
    }

    @Test
    void blankContentThrows() {
        server.expect(requestTo(URL)).andRespond(envelope("   ", "stop"));
        assertUnusable();
    }

    @Test
    void truncatedResponseThrows() {
        server.expect(requestTo(URL)).andRespond(envelope(valid(), "length"));
        assertUnusable();
    }

    @Test
    void noChoicesThrows() {
        server.expect(requestTo(URL)).andRespond(withSuccess("{\"choices\":[]}", MediaType.APPLICATION_JSON));
        assertUnusable();
    }

    @Test
    void contentThatIsNotTheExpectedJsonThrows() {
        server.expect(requestTo(URL)).andRespond(ok("not json"));
        assertUnusable();
    }

    @Test
    void unknownOrMissingCriterionThrows() {
        server.expect(requestTo(URL)).andRespond(ok(
                "{\"rubricScores\":[{\"criterion\":\"Correctness\",\"score\":1},{\"criterion\":\"Invented\",\"score\":1}]}"));
        assertUnusable();
        server.expect(requestTo(URL)).andRespond(ok("{\"rubricScores\":[{\"criterion\":\"Correctness\",\"score\":1}]}"));
        assertUnusable();
        server.expect(requestTo(URL)).andRespond(ok(
                "{\"rubricScores\":[{\"criterion\":\"Correctness\",\"score\":1},{\"criterion\":\"correctness \",\"score\":1}]}"));
        assertUnusable();
    }

    @Test
    void scoreOutsideRangeThrows() {
        for (String score : new String[] {"-1", "6", "\"3\"", "null"}) {
            server.expect(requestTo(URL)).andRespond(ok(
                    "{\"rubricScores\":[{\"criterion\":\"Correctness\",\"score\":" + score
                            + "},{\"criterion\":\"Style\",\"score\":1}]}"));
            assertUnusable();
        }
        server.expect(requestTo(URL)).andRespond(ok(
                "{\"rubricScores\":[{\"criterion\":\"Correctness\",\"score\":1},{\"criterion\":\"Style\",\"score\":4}]}"));
        assertUnusable();
    }

    @Test
    void dropsAnnotationsThatDoNotMatchSource() {
        server.expect(requestTo(URL)).andRespond(ok(scores() + ",\"annotations\":["
                + ann("ghost.py", 2, "STYLE", "print(i)") + ","
                + ann("main.py", 0, "STYLE", "print(i)") + ","
                + ann("main.py", 4, "STYLE", "print(i)") + ","
                + ann("main.py", 2, "STYLE", "print(i)") + ","
                + ann("main.py", 2, "STYLE", "   ") + ","
                + ann("main.py", 3, "STYLE", "  print(i)  ") + "]}"));
        AiReview review = service.review("s", FILES, RUBRIC, List.of());
        assertThat(review.annotations()).extracting("line", "snippet")
                .containsExactly(Tuple.tuple(3, "print(i)"));
    }

    @Test
    void dropsUnknownCategories() {
        server.expect(requestTo(URL)).andRespond(ok(scores() + ",\"annotations\":["
                + ann("main.py", 3, "PERFORMANCE", "print(i)") + ","
                + ann("main.py", 3, "STYLE", "print(i)") + ","
                + ann("main.py", 3, "LOGIC_ERROR", "print(i)") + ","
                + ann("main.py", 3, "SECURITY", "print(i)") + ","
                + ann("main.py", 3, "BUG", "print(i)") + ","
                + ann("main.py", 3, "style", "print(i)") + "]}"));
        AiReview review = service.review("s", FILES, RUBRIC, List.of());
        assertThat(review.annotations()).extracting("category")
                .containsExactly("PERFORMANCE", "STYLE", "LOGIC_ERROR", "SECURITY");
    }

    @Test
    void keepsAtMostTenAnnotations() {
        StringBuilder list = new StringBuilder();
        for (int i = 0; i < 12; i++) {
            list.append(i == 0 ? "" : ",").append(ann("main.py", 3, "STYLE", "print(i)").replace("suggestion\":\"x", "suggestion\":\"" + i));
        }
        server.expect(requestTo(URL)).andRespond(ok(scores() + ",\"annotations\":[" + list + "]}"));
        AiReview review = service.review("s", FILES, RUBRIC, List.of());
        assertThat(review.annotations()).hasSize(10);
        assertThat(review.annotations().get(9).suggestion()).isEqualTo("9");
    }

    @Test
    void crlfFilesAreNumberedAndValidatedWithTheSameSplit() throws Exception {
        Map<String, String> files = Map.of("a.py", "x = 1\r\ny = 2\r\n");
        server.expect(requestTo(URL)).andExpect(capture()).andRespond(ok(scores() + ",\"annotations\":["
                + ann("a.py", 2, "STYLE", "y = 2") + "," + ann("a.py", 3, "STYLE", "") + "]}"));
        AiReview review = service.review("s", files, RUBRIC, List.of());
        assertThat(userPayload().at("/files/a.py").asText()).isEqualTo("1: x = 1\n2: y = 2");
        assertThat(review.annotations()).extracting("line").containsExactly(2);
    }

    @Test
    void textFromModelLosesNulAndUnpairedSurrogates() {
        server.expect(requestTo(URL)).andRespond(ok(
                "{\"rubricScores\":[{\"criterion\":\"Correctness\",\"score\":1,\"comment\":\"a\\u0000b\\ud800c\\ud83d\\ude00\"},"
                        + "{\"criterion\":\"Style\",\"score\":1,\"comment\":\"\\udc00ok\"}]}"));
        AiReview review = service.review("s", FILES, RUBRIC, List.of());
        assertThat(review.rubric().get(0).comment()).isEqualTo("abc\uD83D\uDE00");
        assertThat(review.rubric().get(1).comment()).isEqualTo("ok");
    }

    @Test
    void hiddenTestsSendOnlyNameAndOutcome() throws Exception {
        List<TestResult> tests = List.of(
                new TestResult("secret case", true, false, true, 1, "HID_IN", "HID_EXP", "HID_OUT", "HID_ERR", 7),
                new TestResult("open case", false, true, false, 0, "VIS_IN", "VIS_EXP", "VIS_OUT", "VIS_ERR", 7));
        server.expect(requestTo(URL)).andExpect(capture()).andRespond(ok(valid()));
        service.review("s", FILES, RUBRIC, tests);

        assertThat(requestBody).doesNotContain("HID_IN", "HID_EXP", "HID_OUT", "HID_ERR")
                .contains("secret case", "VIS_IN", "VIS_EXP", "VIS_OUT", "VIS_ERR");
        JsonNode hidden = userPayload().at("/tests/0");
        assertThat(hidden.fieldNames()).toIterable().containsExactlyInAnyOrder("name", "passed", "timedOut");
        assertThat(hidden.get("timedOut").asBoolean()).isTrue();
    }

    @Test
    void visibleTestFieldsAreCappedAndMarked() throws Exception {
        String big = "x".repeat(5000);
        server.expect(requestTo(URL)).andExpect(capture()).andRespond(ok(valid()));
        service.review("s", FILES, RUBRIC, List.of(new TestResult("t", false, true, false, 0, big, big, big, big, 1)));
        for (String field : List.of("stdin", "expectedOutput", "stdout", "stderr")) {
            String sent = userPayload().at("/tests/0/" + field).asText();
            assertThat(sent).startsWith("x".repeat(2000)).hasSizeLessThan(2100).contains("truncated");
        }
    }

    @Test
    void capNeverSplitsASurrogatePair() throws Exception {
        String emoji = "x".repeat(1999) + "\uD83D\uDE00tail";
        server.expect(requestTo(URL)).andExpect(capture()).andRespond(ok(valid()));
        service.review("s", FILES, RUBRIC, List.of(new TestResult("t", false, true, false, 0, "", "", emoji, "", 1)));
        String sent = userPayload().at("/tests/0/stdout").asText();
        for (int i = 0; i < sent.length(); i++) {
            char c = sent.charAt(i);
            if (Character.isHighSurrogate(c)) {
                assertThat(i + 1 < sent.length() && Character.isLowSurrogate(sent.charAt(i + 1))).isTrue();
                i++;
            } else {
                assertThat(Character.isLowSurrogate(c)).isFalse();
            }
        }
        assertThat(sent).contains("truncated");
    }

    @Test
    void rawRuntimeExceptionFromTheClientBecomesFixedAiEvaluationException() {
        RestClient failing = RestClient.builder().requestFactory((uri, method) -> {
            throw new IllegalStateException("boom with student code print(i)", new RuntimeException("cause"));
        }).build();
        DeepSeekEvaluationService s = new DeepSeekEvaluationService(failing, JSON, KEY, "m", "https://api.test");
        assertThatThrownBy(() -> s.review("s", FILES, RUBRIC, List.of()))
                .isInstanceOf(AiEvaluationException.class).hasNoCause()
                .satisfies(e -> assertThat(e.getMessage()).doesNotContain("print(i)", "boom", KEY));
    }

    @Test
    void unknownFinishReasonIsNotEchoed() {
        server.expect(requestTo(URL)).andRespond(envelope(valid(), "evil print(i)"));
        assertUnusable();
        server.expect(requestTo(URL)).andRespond(envelope(valid(), "length"));
        assertThatThrownBy(() -> service.review("s", FILES, RUBRIC, List.of()))
                .hasMessageContaining("length");
    }

    @Test
    void apiKeyIsStripped() {
        RestClient.Builder b = RestClient.builder();
        MockRestServiceServer srv = MockRestServiceServer.bindTo(b).build();
        srv.expect(requestTo(URL)).andExpect(header("Authorization", "Bearer " + KEY)).andRespond(ok(valid()));
        new DeepSeekEvaluationService(b.build(), JSON, KEY + "\n", "m", "https://api.test")
                .review("s", FILES, RUBRIC, List.of());
        srv.verify();
    }

    @Test
    void httpErrorThrowsWithoutLeakingKey() {
        for (HttpStatus status : List.of(HttpStatus.UNAUTHORIZED, HttpStatus.SERVICE_UNAVAILABLE)) {
            server.expect(requestTo(URL)).andRespond(withStatus(status).contentType(MediaType.APPLICATION_JSON)
                    .body("{\"error\":\"Authentication failed, key sk-super-s*** invalid\"}"));
            assertThatThrownBy(() -> service.review("s", FILES, RUBRIC, List.of()))
                    .isInstanceOf(AiEvaluationException.class)
                    .hasMessageContaining(String.valueOf(status.value()))
                    .satisfies(e -> assertThat(e.getMessage()).doesNotContain("sk-", KEY, "Authorization", "Bearer", "print(i)"))
                    .hasNoCause();
            server.reset();
        }
    }

    @Test
    void blankApiKeyIsRejectedNamingTheVariable() {
        assertThatThrownBy(() -> new DeepSeekEvaluationService(JSON, "  ", "m", "https://api.test"))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("DEEPSEEK_API_KEY");
    }

    private void assertUnusable() {
        assertThatThrownBy(() -> service.review("s", FILES, RUBRIC, List.of()))
                .isInstanceOf(AiEvaluationException.class)
                .satisfies(e -> assertThat(e.getMessage()).doesNotContain(KEY, "print(i)"));
        server.reset();
    }

    private RequestMatcher capture() {
        return request -> requestBody = ((MockClientHttpRequest) request).getBodyAsString();
    }

    private JsonNode userPayload() throws Exception {
        return JSON.readTree(JSON.readTree(requestBody).at("/messages/1/content").asText());
    }

    private static String scores() {
        return "{\"rubricScores\":[{\"criterion\":\"Correctness\",\"score\":1,\"comment\":\"c\"},"
                + "{\"criterion\":\"Style\",\"score\":1,\"comment\":\"s\"}]";
    }

    private static String valid() {
        return scores() + "}";
    }

    private static String ann(String file, int line, String category, String snippet) {
        return "{\"file\":\"" + file + "\",\"line\":" + line + ",\"category\":\"" + category
                + "\",\"snippet\":\"" + snippet + "\",\"suggestion\":\"x\"}";
    }

    private static ResponseCreator ok(String content) {
        return envelope(content, "stop");
    }

    private static ResponseCreator envelope(String content, String finish) {
        try {
            String body = JSON.writeValueAsString(Map.of("choices", List.of(Map.of(
                    "finish_reason", finish, "message", Map.of("role", "assistant", "content", content)))));
            return withSuccess(body, MediaType.APPLICATION_JSON);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
