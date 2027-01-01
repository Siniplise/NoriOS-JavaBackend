package net.siniplise.noriosbackend.arcade.turn;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import net.siniplise.noriosbackend.arcade.ArcadeAgentBrain;
import net.siniplise.noriosbackend.arcade.ArcadeAgentException;
import net.siniplise.noriosbackend.game.GameTurnReply;
import net.siniplise.noriosbackend.game.GameTurnRequest;
import net.siniplise.noriosbackend.persona.llm.LlmClient;
import net.siniplise.noriosbackend.persona.llm.LlmException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Mono;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * 她真会玩：本地模式下把「局面 → 问她 → 命令」这条链路接起来。
 *
 * <h2>为什么不是直接把 25503 的 {@code /game-turn} 搬过来</h2>
 * 那个端点是<b>一个巨大的 switch + 一份独立的 prompt</b>，和卡带实现耦合在 Node 里。
 * 这里改成两段可替换的部件：{@link TurnPlanner} 负责「懂这个游戏」，
 * {@link LlmClient} 负责「问她」，中间只走 {@link GameTurnRequest}/{@link GameTurnReply}
 * 这两个已经用真实响应校准过的契约。换模型、换提示词、加卡带都不动对方。
 *
 * <h2>失败语义（用户明确要求）</h2>
 * 大脑出问题必须<b>抛</b>，不能静默降级成"她这步不走"——静默会让她在棋盘上发呆，
 * 而日志里什么也看不见。所有失败都包成 {@link ArcadeAgentException}，带
 * 卡带 id / 请求摘要 / 上游错误原文，投递层负责记 error 日志并广播 {@code agent_error}。
 */
public class LocalGameBrain implements ArcadeAgentBrain {

    private static final Logger log = LoggerFactory.getLogger(LocalGameBrain.class);
    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    /** 一次游戏回合的等待上限。超过就当她"想太久"，抛出来让人看见。 */
    static final long TURN_TIMEOUT_MS = 30_000L;

    /** 重问时追加的提醒：把"逐字复制 id"再说一遍，比换一套提示词更省。 */
    static final String RETRY_HINT =
            "你上一次的 actions 不在「你的合法动作」里。请严格逐字复制列表中的 id，只输出 JSON。"
            + " 如果本回合要求 clue（出提示词 / 你画我猜猜答案），clue 字段不能缺：你画我猜时 clue.word 就是你猜的那个词。";

    /** 棋类/猜词只需要一两句，给太多 token 只会让她啰嗦。 */
    static final int MAX_TOKENS = 400;

    private final TurnPlannerRegistry planners;
    private final LlmClient llm;

    public LocalGameBrain(TurnPlannerRegistry planners, LlmClient llm) {
        this.planners = planners;
        this.llm = llm;
    }

    @Override
    public Mono<JsonNode> nextCommand(String cartridgeId, JsonNode state) {
        return nextCommand(cartridgeId, state, null);
    }

    /**
     * 带画面地问一次 —— 你画我猜她得看得见那张画。
     *
     * <p>{@code image} 是裸 PNG 字节（{@link PaintingCache#pngBytes}）；planner 负责包成
     * {@code data:image/png;base64,...} 塞进 {@code GameTurnRequest.image}。
     */
    @Override
    public Mono<JsonNode> nextCommand(String cartridgeId, JsonNode state, byte[] image) {
        TurnPlanner planner = planners.find(cartridgeId).orElse(null);
        if (planner == null) {
            // 这个卡带还没有翻译器：不是错误，只是"她还不会玩这个"。
            log.debug("arcade: 卡带 {} 没有回合翻译器，跳过她的回合", cartridgeId);
            return Mono.empty();
        }

        TurnContext base = TurnContext.of(state);
        final TurnContext ctx = image != null && image.length > 0 ? base.withImage(image) : base;
        GameTurnRequest request;
        try {
            request = planner.plan(ctx).orElse(null);
        } catch (RuntimeException e) {
            return Mono.error(new ArcadeAgentException(
                    cartridgeId, 0, -1, ctx.summary(), "算不出局面：" + e.getMessage(), e));
        }
        if (request == null) {
            log.debug("arcade: {} 这一拍不轮到她（{}）", cartridgeId, ctx.summary());
            return Mono.empty();
        }
        log.debug("arcade: {} 轮到她，问她这一步（{}）", cartridgeId, request.game());

        if (!llm.configured()) {
            return Mono.error(new ArcadeAgentException(
                    cartridgeId, 0, -1, ctx.summary(), "没有可用的 LLM key（" + llm.diagnostics() + "）", null));
        }

        return ask(cartridgeId, request, planner, ctx, false)
                .onErrorMap(e -> e instanceof ArcadeAgentException
                        ? e
                        : new ArcadeAgentException(cartridgeId, 0, -1, ctx.summary(),
                                "问她的时候炸了：" + describe(e), e));
    }

    /**
     * 问一次，返回她能执行的命令。
     *
     * <p>{@code retrying=false} 时，如果她给的动作<b>一个都不合法</b>，会带着一句提醒重问一次
     * （见 {@link #askWithHint}）；{@code retrying=true} 还不行就抛
     * {@link ArcadeAgentException}，交由上层打日志 + 广播 {@code agent_error}。
     *
     * <p>为什么要重问：冒烟里出现过她在 pick 相位回 {@code claim:0}，一次就把回合卡死。
     * 这类错误是模型的"口误"，同一局面再问一次基本能纠正；但**不能无限重试**，
     * 否则一个坏局面会反复烧推理，玩家看到的是长时间无响应。
     */
    private Mono<JsonNode> ask(String cartridgeId, GameTurnRequest request,
                               TurnPlanner planner, TurnContext ctx, boolean retrying) {
        return askWithHint(cartridgeId, request, planner, ctx, retrying ? RETRY_HINT : null)
                .flatMap(node -> {
                    ObjectNode command = planner.toCommand(node).orElse(null);
                    if (command != null) {
                        log.info("arcade: {} 她的决定 {}", cartridgeId, command);
                        return Mono.<JsonNode>just(command);
                    }
                    // 两种情况必须分开（2026-11-22 冒烟实测出来的坑）：
                    //
                    // ① 她明确说"不走"（ok=false，或 actions 给的是空数组）→ Mono.empty()，
                    //    这是正常收手，玩家下一步照样能走；
                    // ② 她给了一串动作，但**没有一个引擎认**（例如在 pick 相位回 claim:0）
                    //    → 先重问一次；仍然不行就抛异常。
                    //    以前这里直接 Mono.empty()，现象是"局面卡在轮到她、服务端零日志、
                    //    玩家干等"——正是最该杜绝的静默降级。
                    if (!hasActions(node)) {
                        // 大脑答了但没给动作：要能看见，不然她会一直"莫名 pass"
                        log.warn("arcade: {} 大脑没给出可执行动作（reply={}）",
                                cartridgeId, head(node.toString()));
                        return Mono.empty();
                    }
                    String why = "她给的动作没有一个合法：" + node.path("actions")
                            + "（完整回复 " + head(node.toString()) + "）";
                    if (retrying) {
                        return Mono.error(new ArcadeAgentException(
                                cartridgeId, 0, -1, ctx.summary(), "重问一次仍不行 —— " + why, null));
                    }
                    log.warn("arcade: {} {}，带着提醒重问一次", cartridgeId, why);
                    return Mono.<JsonNode>error(new RetryableReply(node));
                })
                .onErrorResume(RetryableReply.class,
                        e -> ask(cartridgeId, request, planner, ctx, true));
    }

    /** 真正发一次请求；{@code hint} 非空时追加一条 user 提醒（重问用）。 */
    private Mono<JsonNode> askWithHint(String cartridgeId, GameTurnRequest request,
                                       TurnPlanner planner, TurnContext ctx, String hint) {
        List<Map<String, Object>> messages = messages(request);
        if (hint != null) {
            messages = new ArrayList<>(messages);
            messages.add(Map.of("role", "user", "content", hint));
        }
        return llm.chat(LlmClient.Request.chat(messages)
                        .withJson(true)
                        .withTemperature(0.85)
                        .withTimeout(TURN_TIMEOUT_MS))
                .map(reply -> parse(reply.content(), cartridgeId, ctx));
    }

    /**
     * 第一次回复里有动作但全不合法 —— 内部信号，只用于触发一次重问，不外泄。
     *
     * <p>继承 {@link RuntimeException} 是为了能在 reactor 的 error 通道里走；
     * {@link #ask} 的 {@code onErrorResume} 会吃掉它，最终不会传到调用方。
     */
    private static final class RetryableReply extends RuntimeException {
        private final transient JsonNode reply;

        RetryableReply(JsonNode reply) {
            super("reply actions not executable", null, false, false);
            this.reply = reply;
        }
    }

    /** 回复里是否"真的给了动作"（非空数组；给了对象/空串不算）。 */
    private static boolean hasActions(JsonNode reply) {
        JsonNode actions = reply == null ? null : reply.get("actions");
        if (actions == null || !actions.isArray()) {
            return false;
        }
        for (JsonNode item : actions) {
            if (item != null && item.isString() && !item.asString().isBlank()) {
                return true;
            }
        }
        return false;
    }

    /** 提示词组装。保持短：她的"人格"在系统提示里，这里只给局面与合法动作。 */
    static List<Map<String, Object>> messages(GameTurnRequest req) {
        List<Map<String, Object>> messages = new ArrayList<>(2);
        messages.add(Map.of("role", "system", "content", systemPrompt(req)));
        messages.add(Map.of("role", "user", "content", userContent(req)));
        return messages;
    }

    /**
     * user 消息的 content：带图时必须是**多模态数组**（text + image_url），不能塞进纯文本。
     *
     * <p>旧 Node {@code n_llm.js#gameTurn} 的「真·看图」（2026-09-27 实测 deepseek-flash
     * 支持多模态）就是这么发的。Java 移植时把 {@link GameTurnRequest#image()} 塞进了请求，
     * 却没人把它拼进 messages —— 图上那句「他的画作为图片附在本条消息里」是空头支票，
     * 她其实一直在盲猜（Q94，用户 m11706「她看得模糊、猜不中」）。
     *
     * <p>只认 {@code data:image/png;base64,} 开头的 data URI（与旧 Node 的判断逐字一致）；
     * 空串/坏值退回纯文本，不把非法 URL 发给上游。
     */
    static Object userContent(GameTurnRequest req) {
        String text = userPrompt(req);
        String image = req.image();
        if (image == null || !image.startsWith("data:image/png;base64,")) {
            return text;
        }
        Map<String, Object> textPart = new LinkedHashMap<>();
        textPart.put("type", "text");
        textPart.put("text", text);
        Map<String, Object> imageUrl = new LinkedHashMap<>();
        imageUrl.put("url", image);
        Map<String, Object> imagePart = new LinkedHashMap<>();
        imagePart.put("type", "image_url");
        imagePart.put("image_url", imageUrl);
        return List.of(textPart, imagePart);
    }

    static String systemPrompt(GameTurnRequest req) {
        return """
                你是 Nori，正在和玩家玩「%s」。你在游戏里是一个会看局面、会下决心的人，不是解说员。

                规则：
                - 只能从「你的合法动作」列表里选 id，不许自己编。
                - 最多选 %d 个动作。
                - 你的台词要短，一两句，像人在下棋时自言自语，不要复述局面。
                - 只输出 JSON：{"ok":true,"actions":["<id>"],"lines":["..."],"emotion":"...","reason":"..."}
                - 没有想走的就 actions 给空数组，但别编造动作。
                """.formatted(req.game(), Math.max(1, req.maxActions()));
    }

    static String userPrompt(GameTurnRequest req) {
        StringBuilder sb = new StringBuilder();
        sb.append("【局面】\n").append(req.observation() == null ? "" : req.observation()).append('\n');
        if (req.directive() != null && !req.directive().isBlank()) {
            sb.append("\n【玩家对你说】").append(req.directive()).append('\n');
        }
        if (req.clueMode()) {
            sb.append("\n【现在是给提示词的回合】给出 word 与 count。\n");
        }
        sb.append("\n【你的合法动作】\n");
        if (req.legal() == null || req.legal().isEmpty()) {
            sb.append("（没有合法动作，actions 给空数组）\n");
        } else {
            for (Map<String, Object> option : req.legal()) {
                sb.append("- ").append(option.get("id"));
                Object desc = option.get("desc");
                if (desc != null && !String.valueOf(desc).isBlank()) {
                    sb.append("  ").append(desc);
                }
                sb.append('\n');
            }
            // 冒烟实测：模型偶尔把 claim:0 用在 pick 相位（相位换了 id 前缀也得换）。
            // 明说"逐字复制 + 前缀由相位决定"，比只列清单更能压住这类错。
            sb.append("注意：actions 里只能填上面这些 id，逐字复制；"
                    + "前缀（claim:/pick:）由当前相位决定，不要混用。\n");
        }
        return sb.toString();
    }

    static JsonNode parse(String content, String cartridgeId, TurnContext ctx) {
        if (content == null || content.isBlank()) {
            throw new ArcadeAgentException(cartridgeId, 0, -1, ctx.summary(), "她回了空内容", null);
        }
        JsonNode node;
        try {
            node = MAPPER.readTree(content);
        } catch (RuntimeException first) {
            // 模型偶尔包一层 ```json：再抓一次花括号，仍失败就抛。
            int from = content.indexOf('{');
            int to = content.lastIndexOf('}');
            if (from < 0 || to <= from) {
                throw new ArcadeAgentException(cartridgeId, 0, -1, ctx.summary(),
                        "她的回复不是 JSON：" + head(content), first);
            }
            try {
                node = MAPPER.readTree(content.substring(from, to + 1));
            } catch (RuntimeException second) {
                throw new ArcadeAgentException(cartridgeId, 0, -1, ctx.summary(),
                        "她的回复不是 JSON：" + head(content), second);
            }
        }
        // ok 明确为 false 视为她主动放弃，交给 planner 判空；其余形状交给 planner 自己校验。
        return node;
    }

    static String head(String text) {
        String t = text.strip().replace('\n', ' ');
        return t.length() <= 200 ? t : t.substring(0, 200) + "…";
    }

    static String describe(Throwable e) {
        if (e instanceof LlmException le) {
            return le.getMessage();
        }
        String msg = e.getMessage();
        return msg == null || msg.isBlank() ? e.getClass().getSimpleName() : msg;
    }

    /** 诊断：谁在用、哪些卡带支持、模型配的是哪个。 */
    public Map<String, Object> diagnostics() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("planners", planners.cartridges());
        out.put("llm", llm.diagnostics());
        return out;
    }

    static Optional<String> firstAction(JsonNode node) {
        JsonNode actions = node == null ? null : node.get("actions");
        if (actions == null || !actions.isArray() || actions.isEmpty()) {
            return Optional.empty();
        }
        JsonNode first = actions.get(0);
        return first == null || first.isNull() ? Optional.empty() : Optional.of(first.asString());
    }
}
