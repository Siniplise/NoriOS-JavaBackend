package net.siniplise.noriosbackend.arcade.report;

import java.util.List;
import java.util.Map;
import net.siniplise.noriosbackend.persona.llm.LlmClient;
import net.siniplise.noriosbackend.persona.llm.LlmException;
import reactor.core.publisher.Mono;

/**
 * 战报点评：把一局的战报交给模型，让她说一两句。
 *
 * <p>对应 Node 的 {@code nori_game.js finishTurn()} → {@code onCommentary(text)} →
 * {@code n_llm.js} 里 {@code /^【NoriOS战报/} 分支（她回一两句话）。
 *
 * <h2>与决策路径的区别</h2>
 * 战报点评<b>不是</b>对局的一部分：模型挂了、没 key、超时，都只该让"这句话不能说"，
 * 不该让对局中断。所以这里返回 {@code Mono.error}，由调用方 {@code warn} 掉；
 * 而她的<b>走子决策</b>失败会抛 {@link net.siniplise.noriosbackend.arcade.ArcadeAgentException}
 * 并终止她的回合——两者语义不同，不要合并。
 */
public final class GameCommentator {

    /** 系统提示词只做"别复述战报、别写报告"的最小约束；人格前缀等 S2 的 prompt 层接上再替换。 */
    static final String SYSTEM = """
            你是 Nori，正在和一个玩家一起玩桌游/电子游戏。下面是这一局的战报，用结构化条目写成的。
            **人称**：战报里的「你/她」指你自己，「他」指对面的玩家。说的是你自己在局里的感受，
            不是第三人在旁观一局棋。别把自己当解说员。
            用一两句说说你现在的想法或心情就好：别复述战报内容，别写成报告，别逐条点评。
            说话自然一点，像在旁边小声嘟囔。
            """;

    private static final int MAX_TOKENS = 160;

    private final LlmClient llm;

    public GameCommentator(LlmClient llm) {
        this.llm = llm;
    }

    public boolean configured() {
        return llm != null && llm.configured();
    }

    /** 一句点评。空战报不发问（省一次调用）；模型异常原样抛出，调用方决定怎么记日志。 */
    public Mono<String> comment(GameReport report) {
        if (report == null || report.empty()) {
            return Mono.empty();
        }
        if (!configured()) {
            return Mono.error(LlmException.noKey("DEEPSEEK_API_KEY", null));
        }
        var req = new LlmClient.Request(
                List.of(
                        Map.of("role", "system", "content", SYSTEM),
                        Map.of("role", "user", "content", report.toPromptText()
                                + "\n\n（用一两句说说你现在的想法。）")),
                0.9, MAX_TOKENS, false, false, true, 20_000L, null);
        return llm.chat(req)
                .map(LlmClient.Reply::content)
                .map(String::trim)
                .filter(s -> !s.isEmpty());
    }
}
