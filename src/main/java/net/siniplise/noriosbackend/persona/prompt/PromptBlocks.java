package net.siniplise.noriosbackend.persona.prompt;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

import net.siniplise.noriosbackend.persona.memory.Hit;

import tools.jackson.databind.JsonNode;

/**
 * 拼 prompt 的四个"状态块"（{@code n_llm.js:467-548}）。
 *
 * <h2>顺序即权重，块也是顺序的一部分</h2>
 * {@link net.siniplise.noriosbackend.persona.prompt.PromptBuilder} 把这些块按固定顺序拼进
 * 一条 system 消息，越靠后越贴近用户消息、指令权重越高。所以这四块的内容变化
 * 会被她读成"变化的状态"，而放进人格区的文本会被读成"她是谁"。
 * 这里每一块都自带头部标记（{@code 【…】}），一个是为了让她分清来源，
 * 另一个是为了在日志/测试里能一眼定位。
 *
 * <h2>{@code workingBlock} 的 src 分支为什么不能省</h2>
 * {@code working} 里混着四类完全不说话的人写的东西：玩家说的话、她的台词、
 * 对局系统条目、芯片读出的正文。兜底分支统一渲染成「他：」，
 * 于是"系统备注"会被她读成"玩家说过的话"（源注释：B-015 那一类错误）。
 * 每条 {@code src} 分支的存在理由在源文件里都有实测记录，移植时一条都没有合并。
 *
 * <p>纯函数：只读入参，不碰 state。</p>
 */
public final class PromptBlocks {

    /** JS 的 {@code \s}（比 Java 默认的 ASCII 六种宽），这里只用于 {@code ^【扫描】\s*} 这类去前缀。 */
    private static final String WS = "[\\t\\n\\u000B\\f\\r \\u00A0\\u1680\\u2000-\\u200A\\u2028\\u2029\\u202F\\u205F\\u3000\\uFEFF]";

    private static final Pattern REPORT_PREFIX = Pattern.compile("^【NoriOS战报·[^】]*】");
    private static final Pattern REPORT_TAIL = Pattern.compile("。?Nori，说两句[\\s\\S]*$");
    private static final Pattern GAME_PREFIX = Pattern.compile("^\\[对局·([^\\]]*)\\]");
    private static final Pattern CHIP_PREFIX = Pattern.compile("^【扫描】" + WS + "*");
    private static final Pattern MEM_PREFIX = Pattern.compile("^【经历】" + WS + "*");

    private PromptBlocks() {
    }

    /**
     * 人格状态块：五个 0~100 的百分数 + 心情 + 想做的事。
     *
     * <p>头部那句"绝不要说出这些数值"是必要的：这些数字一旦被复述（"我的信任度是 45"）
     * 就破戏了。它同时声明"这只是状态、不是身份"，与 ANCHOR 里那条冲突规则配套。</p>
     */
    public static String personaBlock(JsonNode persona) {
        JsonNode p = persona == null ? PromptBuilder.NODES.objectNode() : persona;
        return "【你此刻的人格状态 · 只是状态记录、不是你的身份；只作语气依据，绝不要说出这些数值】\n"
                + "信任 " + pct(p.path("trust").asDouble(0))
                + " ｜ 亲密 " + pct(p.path("intimacy").asDouble(0))
                + " ｜ 好奇 " + pct(p.path("curiosity").asDouble(0))
                + " ｜ 不安 " + pct(p.path("fear").asDouble(0))
                + " ｜ 怀疑 " + pct(p.path("suspicion").asDouble(0)) + "\n"
                + "心情：" + p.path("mood").asString("neutral")
                + " ｜ 此刻想做的事：" + p.path("goal").asString("");
    }

    /**
     * 印象块：她对"眼前这个人"的动态画像（另一路 LLM 每轮重写，≤120 字）。
     *
     * <p>空的时候不能整块省略 —— 省略会让她以为"没有这段信息"，而实际语义是
     * "刚认识、还没形成印象"。所以空态也输出一句，并明确写作"刚刚认识而已"。</p>
     */
    public static String cardBlock(String card, int cardTurn) {
        if (card == null || card.isEmpty()) {
            return "【你对眼前这个人的印象 · 只是印象，不是身份】\n还没有形成完整的印象，刚刚认识而已。";
        }
        return "【你对眼前这个人的印象 · 只是印象，不是身份；动态更新于第 " + cardTurn + " 轮】\n" + card;
    }

    /**
     * 召回块：主命中最多样例化 4 条，附带远期摘要与被勾起的邻居。
     *
     * <p>每条格式 {@code - 摘要（事实1、事实2）}，事实最多 3 条：再多就把 120 字的摘要淹了。
     * 空态同样要显式说"一片空白"，而不是留白 —— 让她知道"就是想不起来"，
     * 而不是"系统忘了给我记忆"。</p>
     */
    public static String memoryBlock(List<Hit> hits, List<Hit> expand, String digest) {
        List<Hit> hs = hits == null ? List.of() : hits;
        List<Hit> ex = expand == null ? List.of() : expand;
        if (hs.isEmpty() && ex.isEmpty()) {
            return "【此刻想起的事】\n（一片空白，只记得眼前这个人）";
        }
        List<String> lines = new ArrayList<>();
        for (Hit h : hs.subList(0, Math.min(4, hs.size()))) {
            lines.add(fmt(h, null));
        }
        StringBuilder s = new StringBuilder("【此刻想起的事 · 越靠前越清晰】\n")
                .append(String.join("\n", lines));
        if (digest != null && !digest.isEmpty()) {
            s.append("\n【更远处还记得的】\n").append(digest);
        }
        if (!ex.isEmpty()) {
            List<String> fuzzy = new ArrayList<>();
            for (Hit h : ex) {
                fuzzy.add(fmt(h, "（有点模糊）"));
            }
            s.append("\n【被连带勾起的】\n").append(String.join("\n", fuzzy));
        }
        return s.toString();
    }

    /**
     * 最近对话块：最后 6 条，按 {@code src} 决定归属人。
     *
     * <p>每条只保留 {@code u}（对方/系统侧）与 {@code a}（她的回应）。换行在她的回应里
     * 会被压成空格 —— 否则 multipart 的块边界会被她的多行台词打乱。</p>
     */
    public static String workingBlock(JsonNode working) {
        List<JsonNode> all = new ArrayList<>();
        if (working != null && working.isArray()) {
            working.forEach(all::add);
        }
        int from = Math.max(0, all.size() - 6);
        List<JsonNode> w = all.subList(from, all.size());
        if (w.isEmpty()) {
            return "【最近的对话】\n（这是最开始）";
        }
        List<String> out = new ArrayList<>();
        for (JsonNode x : w) {
            out.add(workingLine(x));
        }
        return "【最近的对话】\n" + String.join("\n", out);
    }

    /** 单条 working → 一行（内部可能带换行，见各分支）。 */
    static String workingLine(JsonNode x) {
        String u = text(x, "u");
        String a = text(x, "a").replace("\n", " ");
        String src = text(x, "src");
        switch (src) {
            case "report" -> {
                // 对局战报：剥掉机器前缀与"Nori，说两句"指令尾巴，用中性【对局】标记
                String body = REPORT_TAIL.matcher(REPORT_PREFIX.matcher(u).replaceFirst(""))
                        .replaceFirst("").trim();
                return "【对局】" + (body.isEmpty() ? "（这一轮没有新信息）" : body) + "\nNori：" + a;
            }
            case "game" -> {
                String body = GAME_PREFIX.matcher(u).replaceFirst("【对局·$1】").trim();
                return (body.isEmpty() ? "【对局】" : body) + "\nNori：" + a;
            }
            case "truncated" -> {
                // 换局时她的话被打断：系统事件，既不是他说的也不是她说的
                String body = GAME_PREFIX.matcher(u).replaceFirst("【对局·$1】").trim();
                return (body.isEmpty() ? "【对局】" : body) + "\n（系统）" + a;
            }
            case "script" -> {
                // 剧情固定台词由代理注入、不是 LLM 生成，但**是她说过的话** ⇒ 必须渲染成 Nori：
                return (u.isEmpty() ? "【剧情】" : u) + "\nNori：" + a;
            }
            case "chip" -> {
                String body = CHIP_PREFIX.matcher(u).replaceFirst("").trim();
                String head = "【扫描】" + (body.isEmpty() ? "（他让 Nori 用分析芯片扫了一个窗口）" : body);
                return a.isEmpty() ? head : head + "\nNori：" + a;
            }
            case "mem" -> {
                String fromReply = text(x, "a").trim();
                String fallback = MEM_PREFIX.matcher(u).replaceFirst("").trim();
                return "【经历】" + (fromReply.isEmpty() ? fallback : fromReply);
            }
            default -> {
                return "他：" + u + "\nNori：" + a;
            }
        }
    }

    /** 一条命中 → {@code - 摘要（事实1、事实2、事实3）标签}。 */
    static String fmt(Hit h, String tag) {
        JsonNode m = h.card();
        StringBuilder s = new StringBuilder("- ").append(MemoryCardsText.summary(m));
        List<String> facts = facts(m);
        if (!facts.isEmpty()) {
            s.append("（").append(String.join("、", facts.subList(0, Math.min(3, facts.size())))).append("）");
        }
        if (tag != null && !tag.isEmpty()) {
            s.append(tag);
        }
        return s.toString();
    }

    /** 卡片 facts 数组 → List（缺失/非数组当空）。 */
    static List<String> facts(JsonNode card) {
        JsonNode facts = card == null ? null : card.get("facts");
        if (facts == null || !facts.isArray()) {
            return List.of();
        }
        List<String> out = new ArrayList<>(facts.size());
        for (JsonNode f : facts) {
            out.add(f.isNull() ? "" : f.asString());
        }
        return out;
    }

    static String text(JsonNode node, String field) {
        JsonNode v = node == null ? null : node.get(field);
        return v == null || v.isNull() ? "" : v.asString();
    }

    private static long pct(double v) {
        return Math.round(v * 100);
    }

    /** 摘要读取的窄接口，避免 PromptBlocks 为了一个字段去依赖 MemoryCards。 */
    private static final class MemoryCardsText {
        static String summary(JsonNode card) {
            return text(card, "summary");
        }
    }
}
