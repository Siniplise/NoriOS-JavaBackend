package net.siniplise.noriosbackend.arcade.turn;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import net.siniplise.noriosbackend.arcade.ArcadeAgentException;
import net.siniplise.noriosbackend.config.NoriConfig;
import net.siniplise.noriosbackend.game.GameTurnRequest;
import net.siniplise.noriosbackend.persona.llm.LlmClient;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * 本地大脑的形状测试：不连网，上游用 {@code exchangeFunction} 伪造。
 *
 * <p>要守住的三条：<b>①</b> 没注册 planner 的卡带静默跳过，不是错误；
 * <b>②</b> planner 说"轮不到她"时一次 LLM 都不发；
 * <b>③</b> 上游回垃圾必须抛 {@link ArcadeAgentException}（不许降级成"她这步不走"）。
 */
class LocalGameBrainTest {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    /** 最小可用 planner：局面里 {@code turn=="agent"} 才轮到她。 */
    private static final class FakePlanner implements TurnPlanner {
        private final String id;
        private int plans;

        FakePlanner(String id) {
            this.id = id;
        }

        @Override
        public String cartridgeId() {
            return id;
        }

        @Override
        public Optional<GameTurnRequest> plan(TurnContext ctx) {
            plans++;
            if (!"agent".equals(TurnContext.text(ctx.state(), "turn"))) {
                return Optional.empty();
            }
            return Optional.of(new GameTurnRequest(
                    id, "局面：轮到她了", "", List.of(Map.of("id", "e2e4", "desc", "e4")), 1, false, null));
        }

        @Override
        public Optional<ObjectNode> toCommand(JsonNode reply) {
            JsonNode actions = reply == null ? null : reply.get("actions");
            if (actions == null || !actions.isArray() || actions.isEmpty()) {
                return Optional.empty();
            }
            ObjectNode cmd = MAPPER.createObjectNode();
            cmd.put("type", "move");
            cmd.put("id", actions.get(0).asString());
            return Optional.of(cmd);
        }
    }

    /** 只认 e2e4 的 planner：用来模拟"她给的动作全都非法"。 */
    private static final class PickyPlanner implements TurnPlanner {
        private final String id;

        PickyPlanner(String id) {
            this.id = id;
        }

        @Override
        public String cartridgeId() {
            return id;
        }

        @Override
        public Optional<GameTurnRequest> plan(TurnContext ctx) {
            return Optional.of(new GameTurnRequest(
                    id, "局面", "", List.of(Map.of("id", "e2e4", "desc", "e4")), 1, false, null));
        }

        @Override
        public Optional<ObjectNode> toCommand(JsonNode reply) {
            JsonNode actions = reply == null ? null : reply.get("actions");
            if (actions == null || !actions.isArray()) {
                return Optional.empty();
            }
            for (JsonNode a : actions) {
                if ("e2e4".equals(a.asString())) {
                    ObjectNode cmd = MAPPER.createObjectNode();
                    cmd.put("type", "move");
                    cmd.put("id", "e2e4");
                    return Optional.of(cmd);
                }
            }
            return Optional.empty();
        }
    }

    /** 按调用次序回不同 body 的假上游：第一次 {@code first}，之后都是 {@code then}。 */
    private static LlmClient fakeLlmSequence(String first, String then, AtomicInteger calls) {
        WebClient http = WebClient.builder().exchangeFunction(req -> {
            String body = calls.getAndIncrement() == 0 ? first : then;
            return Mono.just(ClientResponse.create(org.springframework.http.HttpStatus.OK)
                    .header("Content-Type", MediaType.APPLICATION_JSON_VALUE)
                    .body(body)
                    .build());
        }).build();
        NoriConfig.Llm cfg = new NoriConfig.Llm("https://example.invalid/v1", "deepseek-flash", 0, true);
        return new LlmClient(cfg, "DEEPSEEK_API_KEY", k -> "test-key", "", http);
    }

    private static LlmClient fakeLlm(String body, AtomicReference<String> seen) {
        WebClient http = WebClient.builder().exchangeFunction(req -> {
            seen.set("called");
            return Mono.just(ClientResponse.create(org.springframework.http.HttpStatus.OK)
                    .header("Content-Type", MediaType.APPLICATION_JSON_VALUE)
                    .body(body)
                    .build());
        }).build();
        NoriConfig.Llm cfg = new NoriConfig.Llm("https://example.invalid/v1", "deepseek-flash", 0, true);
        return new LlmClient(cfg, "DEEPSEEK_API_KEY", k -> "test-key", "", http);
    }

    private static String okBody(String content) {
        return "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":"
                + MAPPER.writeValueAsString(content)
                + "},\"finish_reason\":\"stop\"}],\"usage\":{\"total_tokens\":10}}";
    }

    private static JsonNode state(String turn) {
        ObjectNode s = MAPPER.createObjectNode();
        s.put("turn", turn);
        return s;
    }

    @Test
    @DisplayName("没注册 planner 的卡带：静默跳过，不发请求")
    void unknownCartridgeSkips() {
        AtomicReference<String> seen = new AtomicReference<>();
        LocalGameBrain brain = new LocalGameBrain(
                new TurnPlannerRegistry(List.of()), fakeLlm(okBody("{}"), seen));
        JsonNode out = brain.nextCommand("mystery", state("agent")).block();
        assertThat(out).isNull();
        assertThat(seen.get()).isNull();
    }

    @Test
    @DisplayName("轮不到她：一次 LLM 都不发")
    void notHerTurnSkips() {
        AtomicReference<String> seen = new AtomicReference<>();
        FakePlanner planner = new FakePlanner("chess");
        LocalGameBrain brain = new LocalGameBrain(
                new TurnPlannerRegistry(List.of(planner)), fakeLlm(okBody("{}"), seen));
        JsonNode out = brain.nextCommand("chess", state("player")).block();
        assertThat(out).isNull();
        assertThat(planner.plans).isEqualTo(1);
        assertThat(seen.get()).isNull();
    }

    @Test
    @DisplayName("正常一轮：请求里有 observation 与合法动作，回复转成命令")
    void happyPath() {
        AtomicReference<String> seen = new AtomicReference<>();
        LocalGameBrain brain = new LocalGameBrain(
                new TurnPlannerRegistry(List.of(new FakePlanner("chess"))),
                fakeLlm(okBody("{\"ok\":true,\"actions\":[\"e2e4\"],\"lines\":[\"走吧\"]}"), seen));
        JsonNode out = brain.nextCommand("chess", state("agent")).block();
        assertThat(out).isNotNull();
        assertThat(out.get("type").asString()).isEqualTo("move");
        assertThat(out.get("id").asString()).isEqualTo("e2e4");
        // 请求确实发了一次（提示词内容由 promptCarriesBoardAndLegal 覆盖）
        assertThat(seen.get()).isEqualTo("called");
    }

    @Test
    @DisplayName("她说没事可做：命令为空，不是失败")
    void emptyActionsIsNotAnError() {
        LocalGameBrain brain = new LocalGameBrain(
                new TurnPlannerRegistry(List.of(new FakePlanner("chess"))),
                fakeLlm(okBody("{\"ok\":true,\"actions\":[]}"), new AtomicReference<>()));
        assertThat(brain.nextCommand("chess", state("agent")).block()).isNull();
    }

    @Test
    @DisplayName("第一次动作全不合法：带提醒重问一次，第二次合法就照走")
    void retriesOnceThenSucceeds() {
        AtomicInteger calls = new AtomicInteger();
        LocalGameBrain brain = new LocalGameBrain(
                new TurnPlannerRegistry(List.of(new PickyPlanner("cakeduel"))),
                fakeLlmSequence(okBody("{\"ok\":true,\"actions\":[\"claim:0\"]}"),
                                okBody("{\"ok\":true,\"actions\":[\"e2e4\"]}"), calls));
        JsonNode out = brain.nextCommand("cakeduel", state("agent")).block();
        assertThat(out).isNotNull();
        assertThat(out.get("id").asString()).isEqualTo("e2e4");
        assertThat(calls.get()).isEqualTo(2);   // 确实重问了一次
    }

    @Test
    @DisplayName("重问一次仍然不合法：抛异常（不无限重试）")
    void retriesOnlyOnce() {
        AtomicInteger calls = new AtomicInteger();
        LocalGameBrain brain = new LocalGameBrain(
                new TurnPlannerRegistry(List.of(new PickyPlanner("cakeduel"))),
                fakeLlmSequence(okBody("{\"ok\":true,\"actions\":[\"claim:0\"]}"),
                                okBody("{\"ok\":true,\"actions\":[\"claim:0\"]}"), calls));
        assertThatThrownBy(() -> brain.nextCommand("cakeduel", state("agent")).block())
                .isInstanceOf(ArcadeAgentException.class)
                .hasMessageContaining("重问一次仍不行");
        assertThat(calls.get()).isEqualTo(2);
    }

    @Test
    @DisplayName("她给了动作但没一个引擎认：抛异常，别让回合静默卡住")
    void illegalActionsThrow() {
        // 冒烟实测出来的真事：蛋糕对决里她回 actions:["claim:0"]，而那时是 pick 相位。
        // 旧行为是 toCommand 过滤干净后返回空 → 有人以为"她选择不走"，于是局面停在
        // "轮到她"、服务端一行日志都没有，玩家只能干等。
        LocalGameBrain brain = new LocalGameBrain(
                new TurnPlannerRegistry(List.of(new PickyPlanner("cakeduel"))),
                fakeLlm(okBody("{\"ok\":true,\"actions\":[\"claim:0\"]}"), new AtomicReference<>()));
        assertThatThrownBy(() -> brain.nextCommand("cakeduel", state("agent")).block())
                .isInstanceOf(ArcadeAgentException.class)
                .hasMessageContaining("没有一个合法");
    }

    @Test
    @DisplayName("上游回垃圾：抛 ArcadeAgentException，不静默")
    void garbageThrows() {
        LocalGameBrain brain = new LocalGameBrain(
                new TurnPlannerRegistry(List.of(new FakePlanner("chess"))),
                fakeLlm(okBody("我不太会下棋"), new AtomicReference<>()));
        assertThatThrownBy(() -> brain.nextCommand("chess", state("agent")).block())
                .isInstanceOf(ArcadeAgentException.class)
                .hasMessageContaining("不是 JSON");
    }

    @Test
    @DisplayName("提示词里带上局面与合法动作 id，且要求只输出 JSON")
    void promptCarriesBoardAndLegal() {
        var msgs = LocalGameBrain.messages(new GameTurnRequest(
                "chess", "局面：轮到她了", "",
                List.of(Map.of("id", "e2e4", "desc", "e4")), 1, false, null));
        String system = String.valueOf(msgs.get(0).get("content"));
        String user = String.valueOf(msgs.get(1).get("content"));
        assertThat(system).contains("Nori").contains("JSON");
        assertThat(user).contains("局面：轮到她了").contains("e2e4");
    }

    @Test
    @DisplayName("带 PNG 时 user 消息是多模态数组（text + image_url），图真发给模型")
    void imageIsSentAsMultimodalPart() {
        String png = "data:image/png;base64,iVBORw0KGgo=";
        var msgs = LocalGameBrain.messages(new GameTurnRequest(
                "pictionary", "你画我猜：看着他的画猜", "",
                List.of(Map.of("id", "guess", "desc", "你猜的词")), 1, true, png));
        Object content = msgs.get(1).get("content");
        assertThat(content).isInstanceOf(List.class);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> parts = (List<Map<String, Object>>) content;
        assertThat(parts).hasSize(2);
        assertThat(parts.get(0)).containsEntry("type", "text");
        assertThat(String.valueOf(parts.get(0).get("text"))).contains("你画我猜");
        assertThat(parts.get(1)).containsEntry("type", "image_url");
        @SuppressWarnings("unchecked")
        Map<String, Object> imageUrl = (Map<String, Object>) parts.get(1).get("image_url");
        assertThat(imageUrl).containsEntry("url", png);
    }

    @Test
    @DisplayName("没有图时 user content 保持纯文本（不改成数组）")
    void noImageKeepsPlainText() {
        var msgs = LocalGameBrain.messages(new GameTurnRequest(
                "chess", "局面：轮到她了", "",
                List.of(Map.of("id", "e2e4", "desc", "e4")), 1, false, null));
        assertThat(msgs.get(1).get("content")).isInstanceOf(String.class);
    }

    @Test
    @DisplayName("不是 PNG data URI 的坏值不发给上游，退回纯文本")
    void malformedImageFallsBackToText() {
        var msgs = LocalGameBrain.messages(new GameTurnRequest(
                "pictionary", "看着画猜", "",
                List.of(Map.of("id", "guess", "desc", "猜")), 1, true, "not-a-data-uri"));
        assertThat(msgs.get(1).get("content")).isInstanceOf(String.class);
    }

    @Test
    @DisplayName("diagnostics 能看出谁在支持哪些卡带")
    void diagnostics() {
        LocalGameBrain brain = new LocalGameBrain(
                new TurnPlannerRegistry(List.of(new FakePlanner("chess"), new FakePlanner("codenames"))),
                fakeLlm(okBody("{}"), new AtomicReference<>()));
        assertThat(brain.diagnostics()).containsKey("planners");
        @SuppressWarnings("unchecked")
        List<String> ids = (List<String>) brain.diagnostics().get("planners");
        assertThat(ids).containsExactly("chess", "codenames");
    }
}
