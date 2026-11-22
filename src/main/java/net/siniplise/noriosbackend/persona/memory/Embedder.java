package net.siniplise.noriosbackend.persona.memory;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 记忆检索用的字面特征：256 维字符哈希嵌入 + 中文 bigram 集合 + 关键词。
 *
 * <h2>为什么是这一套"手搓"特征，而不是向量库</h2>
 * 源 {@code n_llm.js:343-365}。回收站里那张 256 维表是**哈希碰撞出来的**，
 * 本身很吵（同义不同字 ≈ 0 相似、陌生字偶然撞维 ≈ 同词），所以 JS 侧从来不
 * 单靠它：{@code retrieve()} 把 cosine 和 bigram Jaccard 再混一次（0.6 / 0.4），
 * 关键词命中再单独加 0.12 分。移植时三件事必须一起搬，否则检索排序会整体漂移。
 *
 * <h2>数值必须落在 float32 上</h2>
 * JS 侧 {@code emb()} 返回 {@code Float32Array}，累加和归一化都在单精度里回绕。
 * 用 {@code double[]} 移植会让 cosine 的第 8 位有效数字开始偏（自相似从
 * 1.0000000079 变成 1.0），排序在分数接近的卡片上就可能换位。
 * 所以这里坚持 {@code float[]}，与源文件字节级一致。
 *
 * <p>纯函数、无状态：所有方法可独立单测。</p>
 */
public final class Embedder {

    /** 哈希嵌入维度，与 {@code n_llm.js#DIM} 一致。 */
    public static final int DIM = 256;

    /**
     * JS 的 {@code \s}（ECMAScript WhiteSpace + LineTerminator）。
     *
     * <p>Java 默认的 {@code \s} 只有 ASCII 六种，BOM / 全角空格 / 不换行空格都不算空白。
     * 人格文本里这几种字符真实存在（{@code standard_memory.md} 带 BOM），
     * 差一个字符就会让整段嵌入换维度。所以显式列出 JS 的字符集。</p>
     */
    private static final Pattern JS_WHITESPACE =
            Pattern.compile("[\\t\\n\\u000B\\f\\r \\u00A0\\u1680\\u2000-\\u200A\\u2028\\u2029\\u202F\\u205F\\u3000\\uFEFF]+");

    /** bigram 只保留汉字基本区 + 拉丁字母 + 数字；标点与空白全部丢掉。 */
    private static final Pattern NON_WORD = Pattern.compile("[^\u4e00-\u9fa5A-Za-z0-9]");

    /** 词法切分：与 {@link #NON_WORD} 互补。 */
    private static final Pattern NON_WORD_SPLIT = Pattern.compile("[^\u4e00-\u9fa5A-Za-z0-9]+");

    private static final Pattern ALNUM_ONLY = Pattern.compile("^[A-Za-z0-9]+$");

    /**
     * 停用词表（{@code n_llm.js:362}，20 + 3 条）。
     * 这些词在每句话里都出现，留在关键词里等于给所有卡片一起加分 —— 等于没加。
     */
    private static final Set<String> KW_STOP = Set.of(
            "我们", "你们", "他们", "这个", "那个", "什么", "怎么", "可以", "现在", "今天",
            "还是", "就是", "因为", "所以", "如果", "一个", "一下", "没有", "不是", "你好",
            "谢谢", "知道", "觉得");

    private Embedder() {
    }

    /**
     * FNV-1a 32 位哈希，按 UTF-16 code unit 迭代（{@code n_llm.js:343}）。
     *
     * <p>返回值是**位模式**：需要 JS {@code h32 >>> 0} 那个无符号数时用
     * {@link Integer#toUnsignedLong(int)}。做数组下标时直接 {@code & (DIM-1)} 即可
     * （DIM 是 2 的幂，无符号取模与掩码等价）。</p>
     */
    public static int h32(String str) {
        int h = 0x811C9DC5; // 2166136261 的 int 位模式
        for (int i = 0; i < str.length(); i++) {
            h ^= str.charAt(i);
            h *= 16777619; // Math.imul：32 位回绕，等价于 Java int 乘法溢出的位模式
        }
        return h;
    }

    /**
     * 文本 → 256 维 L2 归一化嵌入（{@code n_llm.js:345}）。
     *
     * <p>每个位置叠一个字符 2-gram（权重 1）和一个 3-gram（权重 0.5）。
     * 空白先全部删掉，所以「你 好」与「你好」嵌入相同 —— 这是原实现的行为，不是 bug。</p>
     */
    public static float[] emb(String text) {
        float[] v = new float[DIM];
        String t = text == null ? "" : text;
        t = JS_WHITESPACE.matcher(t).replaceAll("");
        if (t.isEmpty()) {
            return v;
        }
        int len = t.length(); // UTF-16 code unit，与 JS 的 str.length 同一个计数
        for (int i = 0; i < len; i++) {
            int end2 = Math.min(i + 2, len);
            v[h32(t.substring(i, end2)) & (DIM - 1)] += 1f;
            if (i + 3 <= len) {
                v[h32(t.substring(i, i + 3)) & (DIM - 1)] += 0.5f;
            }
        }
        double n = 0;
        for (float x : v) {
            n += (double) x * (double) x;
        }
        n = Math.sqrt(n);
        if (n == 0) { // JS `|| 1`：全零向量保持全零，不做 0 除
            n = 1;
        }
        for (int i = 0; i < DIM; i++) {
            v[i] = (float) (v[i] / n);
        }
        return v;
    }

    /**
     * 余弦相似度（{@code n_llm.js:358}）。空数组一律 0；长度不等时只算前 min(len) 维。
     *
     * <p>两个向量都归一化过，所以点积就是余弦；但因为 float32 回绕，自相似不等于 1.0
     * （实测 1.0000000079）。需要"完全相同"判断时不要拿 {@code == 1.0} 比较。</p>
     */
    public static double cosine(float[] a, float[] b) {
        if (a == null || b == null || a.length == 0 || b.length == 0) {
            return 0;
        }
        double s = 0;
        int n = Math.min(a.length, b.length);
        for (int i = 0; i < n; i++) {
            s += (double) a[i] * (double) b[i];
        }
        return s;
    }

    /**
     * 字面 bigram 集合（{@code n_llm.js:360}）：先剔除非汉字/字母/数字，再取所有相邻两字。
     *
     * <p>这就是中文侧真正的"分词"：没有词典，靠"两字切片 + 停用词"近似。
     * 返回 {@link LinkedHashSet} 只为让调试输出稳定，集合语义不受顺序影响。</p>
     */
    public static Set<String> bigrams(String t) {
        String s = NON_WORD.matcher(t == null ? "" : t).replaceAll("");
        Set<String> out = new LinkedHashSet<>();
        for (int i = 0; i + 1 < s.length(); i++) {
            out.add(s.substring(i, i + 2));
        }
        return out;
    }

    /** Jaccard 相似度（{@code n_llm.js:361}）：交集 / 并集，任一空集返回 0。 */
    public static double jaccard(Set<String> a, Set<String> b) {
        if (a == null || b == null || a.isEmpty() || b.isEmpty()) {
            return 0;
        }
        int n = 0;
        for (String x : a) {
            if (b.contains(x)) {
                n++;
            }
        }
        return (double) n / (a.size() + b.size() - n);
    }

    /**
     * 关键词（{@code n_llm.js:363}），按插入序返回去重结果。
     *
     * <p>三条规则，顺序即优先级：</p>
     * <ol>
     *   <li>整段是纯字母数字且长度 ≥ 3 ⇒ 整段转小写收下，**不再切 bigram**（英文词靠这个）；</li>
     *   <li>2~6 字且不是停用词 ⇒ 收下整段；</li>
     *   <li>对每段再切所有 2 字子串，非停用词收下。</li>
     * </ol>
     * <p>"他今天在忙什么"因此得到 {@code [他今, 天在, 在忙, 忙什]}：整段 7 字超长不收，
     * 而"今天""什么"都在停用词表里被滤掉。</p>
     */
    public static List<String> keywords(String t) {
        String s = t == null ? "" : t;
        Set<String> out = new LinkedHashSet<>();
        for (String c : NON_WORD_SPLIT.split(s)) {
            if (c.isEmpty()) {
                continue;
            }
            if (ALNUM_ONLY.matcher(c).matches()) {
                if (c.length() >= 3) {
                    out.add(c.toLowerCase(Locale.ROOT)); // 不用默认 locale：土耳其语环境下 I → ı
                }
                continue;
            }
            if (c.length() >= 2 && c.length() <= 6 && !KW_STOP.contains(c)) {
                out.add(c);
            }
            for (int i = 0; i + 2 <= c.length(); i++) {
                String g = c.substring(i, i + 2);
                if (!KW_STOP.contains(g)) {
                    out.add(g);
                }
            }
        }
        return new ArrayList<>(out);
    }
}
