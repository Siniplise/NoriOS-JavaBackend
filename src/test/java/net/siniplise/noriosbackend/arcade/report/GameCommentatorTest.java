package net.siniplise.noriosbackend.arcade.report;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.concurrent.atomic.AtomicInteger;
import net.siniplise.noriosbackend.config.NoriConfig;
import net.siniplise.noriosbackend.persona.llm.LlmClient;
import net.siniplise.noriosbackend.persona.llm.LlmException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;

/** 战报点评：没 key 要报 {@code NO_KEY}，不是"她这轮不想说话"。 */
class GameCommentatorTest {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private static NoriConfig.Llm llm() {
        return new NoriConfig.Llm("https://example.invalid/v1", "test-model", 5000, false);
    }

    private static GameReport empty() {
        return GameReportFactory.build("chess", null, 3, MAPPER.createArrayNode());
    }

    private static GameReport oneMove() {
        ArrayNode arr = MAPPER.createArrayNode();
        arr.add(MAPPER.readTree(
                "{\"type\":\"move_made\",\"by\":\"agent\",\"from\":\"e7\",\"to\":\"e5\",\"san\":\"e5\"}"));
        return GameReportFactory.build("chess", null, 3, arr);
    }

    private static WebClient okHttp(String content, AtomicInteger calls) {
        return WebClient.builder().exchangeFunction(req -> {
            calls.incrementAndGet();
            String json = "{\"choices\":[{\"message\":{\"content\":" + MAPPER.writeValueAsString(content)
                    + "},\"finish_reason\":\"stop\"}],\"usage\":{\"total_tokens\":12}}";
            return Mono.just(ClientResponse.create(HttpStatus.OK)
                    .header("Content-Type", "application/json")
                    .body(json).build());
        }).build();
    }

    @Test
    @DisplayName("没有 key ⇒ NO_KEY 异常（不能当空回复吞掉）")
    void noKeyIsAnError() {
        var llm = new LlmClient(llm(), "DEEPSEEK_API_KEY", k -> null, "/nonexistent",
                WebClient.builder().build());
        var commentator = new GameCommentator(llm);

        assertThat(commentator.configured()).isFalse();
        assertThatThrownBy(() -> commentator.comment(oneMove()).block())
                .isInstanceOf(LlmException.class)
                .satisfies(e -> assertThat(((LlmException) e).kind())
                        .isEqualTo(LlmException.Kind.NO_KEY));
    }

    @Test
    @DisplayName("空战报不调模型（省一次请求）")
    void emptyReportSkips() {
        AtomicInteger calls = new AtomicInteger();
        var llm = new LlmClient(llm(), "DEEPSEEK_API_KEY", k -> "sk-test", "/nonexistent",
                okHttp("不该被调用", calls));
        var commentator = new GameCommentator(llm);

        assertThat(commentator.comment(empty()).block()).isNull();
        assertThat(calls.get()).isZero();
    }

    @Test
    @DisplayName("有 key ⇒ 取 message.content 并 trim")
    void returnsTrimmedContent() {
        AtomicInteger calls = new AtomicInteger();
        var llm = new LlmClient(llm(), "DEEPSEEK_API_KEY", k -> "sk-test", "/nonexistent",
                okHttp("  这局我看得见你的路子  ", calls));
        var commentator = new GameCommentator(llm);

        assertThat(commentator.comment(oneMove()).block()).isEqualTo("这局我看得见你的路子");
        assertThat(calls.get()).isEqualTo(1);
    }

    @Test
    @DisplayName("模型返回空串 ⇒ 空 Mono（她这轮确实没话）")
    void blankReplyIsEmpty() {
        var llm = new LlmClient(llm(), "DEEPSEEK_API_KEY", k -> "sk-test", "/nonexistent",
                okHttp("   ", new AtomicInteger()));
        assertThat(new GameCommentator(llm).comment(oneMove()).block()).isNull();
    }
}
