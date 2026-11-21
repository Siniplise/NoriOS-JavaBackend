package net.siniplise.noriosbackend.persona.llm;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import net.siniplise.noriosbackend.config.NoriConfig;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.WebClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * LLM 出口的形状测试。不连网：用 {@code exchangeFunction} 伪造上游。
 *
 * <p>重点不是"能不能调通"，而是 {@code n_llm.js} 里那些**踩出来的**约定有没有被继承：
 * reasoning_effort 默认关、noThink 硬关、json 模式带 response_format、
 * 非 2xx 要带上状态码和响应体摘要、没 key 要立刻报（不能发出请求）。
 */
class LlmClientTest {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    @TempDir
    Path dir;

    private static NoriConfig.Llm llm(String baseUrl) {
        return new NoriConfig.Llm(baseUrl, "deepseek-flash", 0, true);
    }

    private LlmClient client(NoriConfig.Llm llm, String personaDir, WebClient http, String... envPairs) {
        Map<String, String> env = new java.util.HashMap<>();
        for (int i = 0; i + 1 < envPairs.length; i += 2) {
            env.put(envPairs[i], envPairs[i + 1]);
        }
        return new LlmClient(llm, "DEEPSEEK_API_KEY", env::get, personaDir, http);
    }

    private static WebClient fakeUpstream(int status, String body, AtomicReference<String> seenBody) {
        return WebClient.builder().exchangeFunction(req -> reactor.core.publisher.Mono.just(
                ClientResponse.create(HttpStatus.valueOf(status))
                        .header("Content-Type", "application/json")
                        .body(body)
                        .build())).build();
    }

    @Test
    @DisplayName("normal: 取 content / finish_reason / usage")
    void parsesReply() {
        String body = """
                {"choices":[{"message":{"content":"嘿嘿"},"finish_reason":"stop"}],
                 "usage":{"total_tokens":42}}
                """;
        LlmClient client = client(llm("https://api.deepseek.com"),
                null, fakeUpstream(200, body, null), "DEEPSEEK_API_KEY", "sk-test");

        LlmClient.Reply reply = client.chat(LlmClient.Request.chat(
                List.of(Map.of("role", "user", "content", "hi")))).block();

        assertThat(reply.content()).isEqualTo("嘿嘿");
        assertThat(reply.finish()).isEqualTo("stop");
        assertThat(reply.usage().path("total_tokens").asInt()).isEqualTo(42);
    }

    @Test
    @DisplayName("baseUrl 不带 /v1 也能拼对（项目 JSON 默认不带，Node 默认带）")
    void normalizesEndpoint() {
        assertThat(LlmClient.completionsEndpoint("https://api.deepseek.com"))
                .isEqualTo("https://api.deepseek.com/v1/chat/completions");
        assertThat(LlmClient.completionsEndpoint("https://api.deepseek.com/v1/"))
                .isEqualTo("https://api.deepseek.com/v1/chat/completions");
        assertThat(LlmClient.completionsEndpoint(""))
                .isEqualTo("https://api.deepseek.com/v1/chat/completions");
    }

    @Test
    @DisplayName("没 key：不发出请求，直接 NO_KEY")
    void noKeyFailsFast() {
        WebClient mustNotBeCalled = WebClient.builder().exchangeFunction(req -> {
            throw new AssertionError("没有 key 时不应发出请求");
        }).build();
        LlmClient client = client(llm("https://api.deepseek.com"), null, mustNotBeCalled);

        assertThat(client.configured()).isFalse();
        assertThatThrownBy(() -> client.chat(LlmClient.Request.chat(List.of())).block())
                .isInstanceOf(LlmException.class)
                .hasMessageContaining("未配置密钥")
                .extracting(e -> ((LlmException) e).kind())
                .isEqualTo(LlmException.Kind.NO_KEY);
    }

    @Test
    @DisplayName("personaDir 下有 _local_key.txt ⇒ 用它（Node 侧线上约定）")
    void fallsBackToLocalKeyFile() throws Exception {
        Files.writeString(dir.resolve("_local_key.txt"), "  sk-local  \n", StandardCharsets.UTF_8);
        String body = """
                {"choices":[{"message":{"content":"ok"},"finish_reason":"stop"}]}
                """;
        LlmClient client = client(llm("https://api.deepseek.com"), dir.toString(),
                fakeUpstream(200, body, null));

        assertThat(client.configured()).isTrue();
        assertThat(client.diagnostics().get("keySource").toString()).startsWith("file:");
        assertThat(client.chat(LlmClient.Request.chat(List.of())).block().content()).isEqualTo("ok");
    }

    @Test
    @DisplayName("非 2xx ⇒ UPSTREAM，带状态码与响应体摘要")
    void upstreamErrorCarriesStatus() {
        LlmClient client = client(llm("https://api.deepseek.com"), null,
                fakeUpstream(500, "{\"error\":\"boom\"}", null), "DEEPSEEK_API_KEY", "sk-test");

        assertThatThrownBy(() -> client.chat(LlmClient.Request.chat(List.of())).block())
                .isInstanceOf(LlmException.class)
                .satisfies(e -> {
                    LlmException ex = (LlmException) e;
                    assertThat(ex.kind()).isEqualTo(LlmException.Kind.UPSTREAM);
                    assertThat(ex.status()).isEqualTo(500);
                    assertThat(ex.getMessage()).contains("boom");
                });
    }

    @Test
    @DisplayName("200 但不是预期形状 ⇒ BAD_BODY（不要把空回复当'她不想说话'）")
    void badShapeIsExplicit() {
        LlmClient client = client(llm("https://api.deepseek.com"), null,
                fakeUpstream(200, "{\"oops\":1}", null), "DEEPSEEK_API_KEY", "sk-test");

        assertThatThrownBy(() -> client.chat(LlmClient.Request.chat(List.of())).block())
                .isInstanceOf(LlmException.class)
                .extracting(e -> ((LlmException) e).kind())
                .isEqualTo(LlmException.Kind.BAD_BODY);
    }

    @Test
    @DisplayName("请求体：默认 reasoning_effort=none；noThink 优先于 think；json 带 response_format")
    void bodyShape() {
        List<Map<String, Object>> msgs = List.of(Map.of("role", "user", "content", "hi"));

        JsonNode plain = LlmClient.buildBody(LlmClient.Request.chat(msgs), "deepseek-flash");
        assertThat(plain.path("reasoning_effort").asString()).isEqualTo("none");
        assertThat(plain.has("response_format")).isFalse();

        JsonNode thinking = LlmClient.buildBody(
                new LlmClient.Request(msgs, 0.85, 900, false, true, false, 0, null), "deepseek-flash");
        assertThat(thinking.has("reasoning_effort")).isFalse();

        JsonNode hardOff = LlmClient.buildBody(
                new LlmClient.Request(msgs, 0.85, 900, false, true, true, 0, null), "deepseek-flash");
        assertThat(hardOff.path("reasoning_effort").asString()).isEqualTo("none");

        JsonNode jsonMode = LlmClient.buildBody(LlmClient.Request.chat(msgs).withJson(true), "deepseek-flash");
        assertThat(jsonMode.path("response_format").path("type").asString()).isEqualTo("json_object");
        assertThat(jsonMode.path("model").asString()).isEqualTo("deepseek-flash");
    }
}
