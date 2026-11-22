package net.siniplise.noriosbackend.persona.prompt;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import net.siniplise.noriosbackend.persona.PromptFixtures;
import net.siniplise.noriosbackend.persona.memory.Hit;
import net.siniplise.noriosbackend.persona.memory.Retriever;
import net.siniplise.noriosbackend.persona.state.PersonaState;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * 四个状态块的逐字输出。
 *
 * <h2>为什么连"空态文案"都要逐字断言</h2>
 * 空态不是"没内容"，而是**有语义的**：{@code cardBlock} 空态说的是"刚认识、还没形成印象"，
 * 不是"这段被省略了"；{@code memoryBlock} 空态说的是"就是想不起来"，
 * 不是"系统没给记忆"。这两种读法会让她说出完全不同的话。
 * 同理 {@code workingBlock} 的每条 {@code src} 分支都决定"这句话是谁说的"——
 * 把系统事件渲染成"他："，她就会对着空气回答。
 *
 * <p>期望值来自 Node 实跑（{@code /tmp/js_expected.json}），不是照 Java 输出抄的。</p>
 */
class PromptBlocksTest {

    private static final JsonNodeFactory NODES = JsonNodeFactory.instance;

    @Test
    @DisplayName("personaBlock：五个百分数取整 + 心情 + 想做的事")
    void personaBlockMatchesNode() {
        String text = PromptBlocks.personaBlock(PromptFixtures.state().persona());
        assertThat(text).isEqualTo(
                "【你此刻的人格状态 · 只是状态记录、不是你的身份；只作语气依据，绝不要说出这些数值】\n"
                        + "信任 45 ｜ 亲密 30 ｜ 好奇 79 ｜ 不安 8 ｜ 怀疑 10\n"
                        + "心情：happy ｜ 此刻想做的事：听他说他在忙什么");
    }

    @Test
    @DisplayName("cardBlock：空态显式说「刚认识」，非空态带轮次")
    void cardBlockBothStates() {
        assertThat(PromptBlocks.cardBlock("", 0)).isEqualTo(
                "【你对眼前这个人的印象 · 只是印象，不是身份】\n还没有形成完整的印象，刚刚认识而已。");
        assertThat(PromptBlocks.cardBlock(null, 0)).isEqualTo(
                "【你对眼前这个人的印象 · 只是印象，不是身份】\n还没有形成完整的印象，刚刚认识而已。");
        assertThat(PromptBlocks.cardBlock("你是陪我一起玩游戏的人。", 6)).isEqualTo(
                "【你对眼前这个人的印象 · 只是印象，不是身份；动态更新于第 6 轮】\n你是陪我一起玩游戏的人。");
    }

    @Test
    @DisplayName("memoryBlock：主命中 4 条 + 远期摘要 + 被勾起的邻居")
    void memoryBlockFull() {
        PersonaState s = PromptFixtures.state();
        Retriever.Retrieval r = new Retriever(s, () -> PromptFixtures.FIX_NOW,
                () -> PromptFixtures.FIX_RANDOM).retrieve("他今天在忙什么");

        String text = PromptBlocks.memoryBlock(r.hits(), r.expand(), s.digest());

        assertThat(text).isEqualTo(
                "【此刻想起的事 · 越靠前越清晰】\n"
                        + "- 他今天在忙什么，我说要等他（在忙工作、会回来）\n"
                        + "- 我叫他别走，他拍了拍我的头（摸头、没有走）\n"
                        + "- 他说他叫Siniplise（名字）\n"
                        + "- 夜光藻像水母一样飘（水母、夜光藻）\n"
                        + "【更远处还记得的】\n他问我在忙什么；我说在数夜光藻。\n"
                        + "【被连带勾起的】\n- 他输了棋有点不开心（下棋、输了）（有点模糊）");
    }

    @Test
    @DisplayName("memoryBlock：digest 为空时不输出「更远处」那一段")
    void memoryBlockWithoutDigest() {
        PersonaState s = PromptFixtures.state();
        Retriever.Retrieval r = new Retriever(s, () -> PromptFixtures.FIX_NOW,
                () -> PromptFixtures.FIX_RANDOM).retrieve("他今天在忙什么");

        String text = PromptBlocks.memoryBlock(r.hits(), List.of(), "");

        assertThat(text).isEqualTo(
                "【此刻想起的事 · 越靠前越清晰】\n"
                        + "- 他今天在忙什么，我说要等他（在忙工作、会回来）\n"
                        + "- 我叫他别走，他拍了拍我的头（摸头、没有走）\n"
                        + "- 他说他叫Siniplise（名字）\n"
                        + "- 夜光藻像水母一样飘（水母、夜光藻）");
    }

    @Test
    @DisplayName("memoryBlock：一条都没想起来时说明「一片空白」，而不是留空")
    void memoryBlockEmpty() {
        assertThat(PromptBlocks.memoryBlock(List.of(), List.of(), ""))
                .isEqualTo("【此刻想起的事】\n（一片空白，只记得眼前这个人）");
    }

    @Test
    @DisplayName("memoryBlock：主命中最多取 4 条，事实最多取 3 个")
    void memoryBlockCaps() {
        PersonaState s = PromptFixtures.state();
        List<Hit> hits = new Retriever(s, () -> PromptFixtures.FIX_NOW, () -> PromptFixtures.FIX_RANDOM)
                .retrieve("他今天在忙什么", 5).hits();
        ObjectNode many = s.memories().addObject();
        many.put("id", "mX");
        many.put("summary", "测试用");
        many.putArray("facts").add("一").add("二").add("三").add("四");
        many.put("at", PromptFixtures.FIX_NOW);
        many.put("importance", 1.0);

        List<Hit> forced = new java.util.ArrayList<>(hits);
        forced.add(0, Hit.of(many, 99, 1, 1, 0));
        String text = PromptBlocks.memoryBlock(forced, List.of(), "");
        assertThat(text).contains("- 测试用（一、二、三）");
        assertThat(text).doesNotContain("四");
        assertThat(text.split("\n", -1)).hasSize(5); // 头部 + 4 条
    }

    @Test
    @DisplayName("workingBlock：空列表说「这是最开始」")
    void workingBlockEmpty() {
        assertThat(PromptBlocks.workingBlock(NODES.arrayNode()))
                .isEqualTo("【最近的对话】\n（这是最开始）");
        assertThat(PromptBlocks.workingBlock(null)).isEqualTo("【最近的对话】\n（这是最开始）");
    }

    @Test
    @DisplayName("workingBlock：只看最后 6 条，且每条按 src 决定「是谁说的」")
    void workingBlockMixed() {
        ArrayNode working = NODES.arrayNode();
        working.addObject().put("u", "【NoriOS战报·森林寻宝】你赢了。Nori，说两句吧！")
                .put("a", "嘿嘿，我赢啦。").put("src", "report");
        working.addObject().put("u", "【NoriOS战报·只截断一半】").put("a", "").put("src", "report");
        working.addObject().put("u", "[对局·chess]（他退出对局了）").put("a", "你怎么走了呀。")
                .put("src", "truncated");
        working.addObject().put("u", "[对局·codenames]（他没说话）").put("a", "嘿嘿，轮到我出题啦。")
                .put("src", "game");
        working.addObject().put("u", "【剧情】一……").put("a", "我好像忘了什么。").put("src", "script");
        working.addObject().put("u", "【扫描】《系统日志》").put("a", "").put("src", "chip");
        working.addObject().put("u", "【扫描】  ").put("a", "好多数据哇。").put("src", "chip");
        working.addObject().put("u", "【经历】他把文件夹打开了").put("a", "【经历】他把文件夹打开了")
                .put("src", "mem");
        working.addObject().put("u", "你叫什么名字？").put("a", "Nori！\n你呢？");

        String text = PromptBlocks.workingBlock(working);

        assertThat(text).isEqualTo(
                "【最近的对话】\n"
                        + "【对局·codenames】（他没说话）\nNori：嘿嘿，轮到我出题啦。\n"
                        + "【剧情】一……\nNori：我好像忘了什么。\n"
                        + "【扫描】《系统日志》\n"
                        + "【扫描】（他让 Nori 用分析芯片扫了一个窗口）\nNori：好多数据哇。\n"
                        + "【经历】【经历】他把文件夹打开了\n"
                        + "他：你叫什么名字？\nNori：Nori！ 你呢？");
    }

    @Test
    @DisplayName("workingBlock：战报剥掉机器前缀与「说两句」尾巴后仍为空，就说这轮没有新信息")
    void workingBlockReportWithoutBody() {
        ArrayNode working = NODES.arrayNode();
        working.addObject().put("u", "【NoriOS战报·x】Nori，说两句").put("a", "嗯。").put("src", "report");
        assertThat(PromptBlocks.workingBlock(working))
                .isEqualTo("【最近的对话】\n【对局】（这一轮没有新信息）\nNori：嗯。");
    }

    @Test
    @DisplayName("workingBlock：芯片条目没有正文时用固定说明句")
    void workingBlockChipWithoutBody() {
        ArrayNode working = NODES.arrayNode();
        working.addObject().put("u", "【扫描】").put("a", "").put("src", "chip");
        assertThat(PromptBlocks.workingBlock(working))
                .isEqualTo("【最近的对话】\n【扫描】（他让 Nori 用分析芯片扫了一个窗口）");
    }
}
