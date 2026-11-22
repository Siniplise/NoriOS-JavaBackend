package net.siniplise.noriosbackend.persona.memory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 字面特征与 Node 侧的数值一致性。
 *
 * <h2>为什么每个期望值都是"手抄的魔数"</h2>
 * 这些方法的输出直接决定记忆排序，任何一位偏差都可能在分数接近的卡片上换位。
 * 期望值是把 {@code n_llm.js} 的原文函数原样抽出来、用同一份输入在 Node 里跑出来的
 * （{@code /tmp/js_ref.mjs}，见 {@code docs/PERSONA_JAVA_PORT.md §8}），
 * 不是"跑一遍 Java 然后把结果写进断言"—— 后者只能锁住现状，锁不住对源行为的一致性。
 */
class EmbedderTest {

    @Test
    @DisplayName("h32 就是 FNV-1a：与 Node 的 h32() 逐值相同")
    void h32MatchesNode() {
        // 空串返回初始值 2166136261，这本身就是一条"没有多加一次异或"的回归防线
        assertThat(Integer.toUnsignedLong(Embedder.h32(""))).isEqualTo(2166136261L);
        assertThat(Integer.toUnsignedLong(Embedder.h32("A"))).isEqualTo(3289118412L);
        assertThat(Integer.toUnsignedLong(Embedder.h32("AB"))).isEqualTo(752165258L);
        assertThat(Integer.toUnsignedLong(Embedder.h32("他今天"))).isEqualTo(1328573840L);
    }

    @Test
    @DisplayName("emb：256 维、按 UTF-16 code unit 叠 2/3-gram、L2 归一化")
    void embMatchesNode() {
        // 单字符：只有一个 2-gram（无 3-gram），归一化后是 1.0
        float[] a = Embedder.emb("a");
        assertThat(a).hasSize(256);
        assertThat((double) a[44]).isCloseTo(1.0, within(1e-15));
        assertThat(nonZeroIndices(a)).containsExactly(44);

        // 四字中文：6 个 2-gram + 2 个 3-gram ⇒ 某个维度被撞到两次（值是对称的 0.4714）
        float[] hello = Embedder.emb("你好世界");
        assertThat((double) hello[26]).isCloseTo(0.4714045226573944, within(1e-15));
        assertThat((double) hello[80]).isCloseTo(0.2357022613286972, within(1e-15));
        assertThat((double) hello[102]).isCloseTo(0.4714045226573944, within(1e-15));
        assertThat(nonZeroIndices(hello)).containsExactly(26, 80, 98, 102, 171, 255);

        // 空白全部先删掉，所以 " a b " 与 "ab" 同一条嵌入（JS 行为，不是笔误）
        float[] spaced = Embedder.emb(" a b ");
        assertThat((double) spaced[202]).isCloseTo(0.7071067690849304, within(1e-15));
        assertThat((double) spaced[229]).isCloseTo(0.7071067690849304, within(1e-15));
        assertThat(nonZeroIndices(spaced)).containsExactly(202, 229);

        // 空文本 ⇒ 全零向量（不是 null，也不是归一化后的全零 NaN）
        assertThat(nonZeroIndices(Embedder.emb(""))).isEmpty();
        assertThat(Embedder.emb(null)).hasSize(256);
    }

    @Test
    @DisplayName("cosine：L2 归一化后点积即余弦，但 float32 回绕让自相似不等于 1.0")
    void cosineMatchesNode() {
        float[] hello = Embedder.emb("你好世界");
        // 这条断言存在的意义：如果有人把 float[] 改成 double[]，这里会从 1.0000000079 变成 1.0
        assertThat(Embedder.cosine(hello, hello)).isCloseTo(1.0000000079183065, within(1e-15));
        // 共享维度为 0 ⇒ 0（不是负数，也不是 NaN）
        assertThat(Embedder.cosine(Embedder.emb("你好"), Embedder.emb("世界"))).isEqualTo(0.0);
        // 任一为空向量 ⇒ 0（源实现显式挡掉了 0 除）
        assertThat(Embedder.cosine(Embedder.emb(""), hello)).isEqualTo(0.0);
        assertThat(Embedder.cosine(null, hello)).isEqualTo(0.0);
    }

    @Test
    @DisplayName("bigrams：剔除非汉字/字母/数字后取所有相邻两字")
    void bigramsMatchNode() {
        assertThat(Embedder.bigrams("他今天在忙什么"))
                .containsExactly("他今", "今天", "天在", "在忙", "忙什", "什么");
        // 空格与叹号都被剔掉，所以 "Hi 你好!" 会跨过标点产生 "i你" —— 源实现如此
        assertThat(Embedder.bigrams("Hi 你好!")).containsExactly("Hi", "i你", "你好");
        assertThat(Embedder.bigrams("abc")).containsExactly("ab", "bc");
        assertThat(Embedder.bigrams("")).isEmpty();
    }

    @Test
    @DisplayName("jaccard：交集/并集；任一空集返回 0")
    void jaccardMatchesNode() {
        assertThat(Embedder.jaccard(Embedder.bigrams("你好世界"), Embedder.bigrams("你好世界")))
                .isEqualTo(1.0);
        assertThat(Embedder.jaccard(Embedder.bigrams("他今天在忙"), Embedder.bigrams("他今天")))
                .isEqualTo(0.5);
        assertThat(Embedder.jaccard(Embedder.bigrams(""), Embedder.bigrams("你好"))).isEqualTo(0.0);
    }

    @Test
    @DisplayName("keywords：纯英文整词、2~6 字整段、以及非停用的两字切片")
    void keywordsMatchNode() {
        // 整段 7 字太长不收；"今天""什么"在停用词表里，于是只剩四个跨词切片
        assertThat(Embedder.keywords("他今天在忙什么")).containsExactly("他今", "天在", "在忙", "忙什");
        assertThat(Embedder.keywords("我想玩游戏 codenames"))
                .containsExactly("我想玩游戏", "我想", "想玩", "玩游", "游戏", "codenames");
        assertThat(Embedder.keywords("你是谁")).containsExactly("你是谁", "你是", "是谁");
        assertThat(Embedder.keywords("")).isEmpty();
    }

    private static List<Integer> nonZeroIndices(float[] v) {
        List<Integer> out = new java.util.ArrayList<>();
        for (int i = 0; i < v.length; i++) {
            if (v[i] != 0f) {
                out.add(i);
            }
        }
        return out;
    }

    @Test
    @DisplayName("关键词与 bigram 对同一段文本给出一致的集合语义（防止有人只改一处）")
    void keywordsAndBigramsAgree() {
        Set<String> bg = Embedder.bigrams("他今天在忙什么");
        assertThat(Embedder.keywords("他今天在忙什么")).isSubsetOf(bg);
    }
}
