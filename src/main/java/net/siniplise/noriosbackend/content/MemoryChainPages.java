package net.siniplise.noriosbackend.content;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * 忆链（MemoraChain）动态页：世界包里只有李翔的官方忆链页，
 * pulse.social 用户页里 frank / mags 的「历史快照 / 忆链」链接
 * （{@code https://memorachain.xyz/site/<handle>}、{@code /snap/<handle>/<date>}）
 * 没有对应页面，点进去 404 白屏（G20）。旧 Node 版 {@code nori_proxy.js} 的
 * {@code buildMemoryChain()} 按 pulse 用户页的帖子时间线现生成；这里延续同一套数据语义，
 * 页面则改按作者官方忆链页（李翔）的示例页结构重做（G21）：
 *
 * <ul>
 *   <li>站点页：官方站点的深色外壳 + 主页头像/统计 +「快照日历」（多月分组、有快照的日期高亮）。</li>
 *   <li>快照页：官方 {@code snap-view} 归档条（上一张/下一张/第几张 + 全部快照入口）
 *       + {@code capture} 里内嵌一份原样的 pulse 主页（侧栏 + profile + 该日期之前最近的 5 条帖子）。</li>
 *   <li>样式、侧栏、点赞条与三段内联脚本都从世界包里的官方忆链页原样提取，不硬编码 CSS，
 *       官方页改了生成页自动跟随。</li>
 * </ul>
 *
 * <p>语义照 Node 版一比一：帖子从 pulse 页正文里按「X 月 Y 日」解析，
 * 快照页照官方录屏抽帧：快照日期来自站点日历高亮，异常快照（frank 07-29 / mags 07-22）里
 * 已编辑的帖子显示为乱码与瞎话，其余帖显示 pulse 原文（含畸变字）。
 * frank 保留 10 张快照、mags 9 张。
 *
 * <p>生成失败不抛：整套只是一层内容补丁，不能把世界包加载拖垮（Node 版同样 try/catch）。
 */
public final class MemoryChainPages {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    /** 官方忆链示例站点页（李翔）的 id：生成页的样式与骨架从它提取。 */
    private static final String SITE_TEMPLATE_ID = "browser.timecapsule.site.lixiang_indata.lixiang_indata";

    /** 官方忆链示例快照页的 id 前缀：归档条、侧栏、帖子点赞条与脚本从它提取。 */
    private static final String SNAP_TEMPLATE_PREFIX = "browser.timecapsule.snap.";

    /** 日历年份：世界内时间线在 2026 年（官方 8 月 1 日排了 6 个空白格 = 周六，与 2026-08-01 一致）。 */
    private static final int CAL_YEAR = 2026;

    /** 要生成忆链快照的手柄与显示名（Node 版 buildMemoryChain 的 g 表）。 */
    private static final String[][] HANDLES = {
        {"frank_mercer48", "弗兰克·默歇尔"},
        {"mags_cole", "麦吉"},
    };

    /**
     * 快照日期表：官方录屏抽帧（docs/NoriOS视频抽帧(手动)/MemoryChain）里站点日历高亮的日期，
     * 不是每天都有快照。frank 10 张、mags 9 张。
     */
    private static final String[][] SNAP_DATES = {
        {"frank_mercer48", "05-04", "05-15", "05-26", "06-06", "06-16", "06-27", "07-08", "07-19", "07-29", "07-30"},
        {"mags_cole", "03-12", "04-01", "04-22", "05-12", "06-01", "06-22", "07-12", "07-22", "07-23"},
    };

    /** 异常快照日期：frank 07-29、mags 07-22 这两张忆链快照「坏掉」了，已编辑的帖子显示成乱码/瞎话。 */
    private static final String[][] ANOMALY_SNAP = {
        {"frank_mercer48", "07-29"},
        {"mags_cole", "07-22"},
    };

    /**
     * 异常快照里的乱码 / 瞎话帖文，按 pulse 里「已编辑」帖的先后顺序一一对应（来自官方录屏抽帧）。
     * 长度对不上时，多出来的已编辑帖退回原文，不会越界。
     */
    private static final String[] ANOMALY_FRANK = {
        "我ㄋ瞧",
        "稿荒梗吹的吹喷塅吹喷崟梗吹噓疝荩酰怎嚼抿预怼",
        "爱了牛相",
        "老尊喊我吃饭喊的不是我名字是另一个名字ㄋ瞧",
        "鸡蛋卷胡萝卜瞎煎到，老尊娃我歌崎爸囔了",
        "歇了歇歇就好了",
        "都在的进门了是我家都在的都在的进门了是我家都在的是",
        "家在哪我要回家门呢哪一扇是我家天快黑了得回家这条路走过一千遍吧怎么越走越长一转身就不认得刚还知道的家在哪边来着推换个推敲没人应空的里头全空从一间接一间一间接一间走不到头墙往后退我越走它越远孩子们别躲快出来听见爸爸说话没小棠你最乖乖出来好好天黑了吃饭丽丽别拉姐姐藏爸爸不生气就是找不到你们腿软跪下趴下来找地凉凉贴脸门缝底下往里看脚呢看不见你们的脚谁关的灯谁把人带走了我数过两个孩子明明两个一个会哭一个爱哭都记得我怎么会不我是他们爸爸啊那我是谁站这儿喊的又是谁回不去了门哪儿都是门哪儿都没有家家在哪要回家我要回家家在哪小棠丽丽你们在哪爸爸找不到家了",
        "碉门口了糟糕怎么插郜检",
        "又做了糊芭蔓牛繁。看着儿子吃饭就澡横",
        "刚发的啥？一看晕一跳，啥时候攥的这么多字……",
        "真".repeat(960),
        "都说臆臆是慢慢失去的过程，可我最近是反过来的，好像老梗散一些不溃于我的俯瞰",
    };

    private static final String[] ANOMALY_MAGS = {
        "\u6211\u521a\u53bb\u7ffb\u804a\u5929\u8bb0\u5f55\u60f3\u786e\u8ba4\u59b9\u59b9\u5b58\u5728\u6211\u4eec\u6700\u540e\u4e00\u53e5\u8bdd\u662f\u5979\u95ee\u6211\u59d0\u4f60\u53c8\u6ca1\u7761\u597d\u5427\u6211\u56de\u7684\u662f\u4f60\u600e\u4e48\u77e5\u9053\u80e1\u6912\u75c5\u4e86\u5bf9\u4e0d\u4e0a\u5bf9\u4e0d\u4e0a\u5979\u95ee\u7684\u548c\u6211\u7b54\u7684\u4e0d\u5728\u540c\u4e00\u6761\u7ebf\u4e0a\u6211\u4eec\u4ece\u90a3\u5929\u8d77\u5c31\u4e0d\u5728\u540c\u4e00\u5f20\u5e95\u7247\u4e0a\u4e86\u5979\u8fd8\u5728A\u7ebf\u6211\u5df2\u7ecf\u6389\u5230\u63a5\u7f1d\u91cc\u6765\u4e86\u73b0\u5728\u5f88\u5b89\u9759\u4e86\u6211\u51b3\u5b9a\u4e24\u8fb9\u90fd\u8bb0\u5f97\u6211\u753b\u8fc7\u753b\u6709\u5b66\u751f\u4e5f\u53ea\u6709\u80e1\u6912\u6709\u59b9\u59b9\u4e5f\u662f\u5168\u662f\u771f\u7684\u540c\u65f6\u662f\u771f\u7684\u8fd9\u6837\u5c31\u4e0d\u75bc\u4e86\u6709\u4eba\u7533\u8bc9\u8bf4\u601d\u60f3\u610f\u8bc6\u88ab\u5f71\u50cf\u4fb5\u5360\u6cd5\u9662\u53d7\u7406\u4e86\u5417\u95e8\u94c3\u54cd\u4e86\u662f\u6765\u63a5\u6211\u53bb\u4e0a\u73ed\u7684\u8f66",
        "\u7a81\u7136\u60f3\u8d77\u8fd9\u91cc\u8fd8\u6709\u4e2a\u53f7\u5f53\u5076\u5c14\u53d1\u65e5\u5e38\u7684\u5c0f\u53f7\u597d\u4e86\u8fd9\u662f\u8fd9\u53f7\u6700\u65e9\u4e00\u6761\u4e0d\u662f\u6211\u53d1\u7684\u662f\u6211\u53d1\u7684\u6211\u6ca1\u8c08\u8fc7\u5e08\u8303\u6211\u8bfb\u8fc7\u5e08\u8303\u4e24\u4e2a\u7248\u672c\u53e0\u5728\u4e00\u8d77\u590d\u66dd\u7387\u5230\u4f6f\u5206\u4e4b\u58f9\u4f6f\u8d30\u62fe\u591a\u51fa\u6765\u7684\u8d30\u62fe\u5c31\u662f\u6f0f\u51fa\u6765\u7684\u59b9\u59b9A\u59b9\u52a0B\u59b9\u672c\u8be5\u597d\u4f6f\u5206\u4e4b\u58f9\u4f6f\u591a\u51fa\u7684\u8d30\u62fe\u6ca1\u6709\u5bb9\u5668\u88c5\u6240\u4ee5\u585e\u8fdb\u80e1\u6912\u91cc\u6240\u4ee5\u80e1\u6912\u8d8a\u6765\u8d8a\u91cd\u6240\u4ee5\u6211\u8d8a\u6765\u8d8a\u60f3\u4e0d\u8d77\u5979",
        "\u6709\u65f6\u5019\u4e0d\u68c0\u67e5\u4e5f\u53d1\u73b0\u4e0d\u4e86\u3002\u6211\u5f88\u591a\u8d26\u53f7\u6211\u90fd\u4e0d\u4e0a\u7f51\u4e86\u5b83\u4eec\u8fd8\u5728\u66ff\u6211\u70b9\u8d5e\u66ff\u6211\u8bf4\u8bdd\u66ff\u6211\u957f\u4ec0\u4e48\u6837\u6211\u9000\u51fa\u6765\u91cd\u65b0\u767b\u5b83\u5df2\u7ecf\u5e2e\u6211\u628a\u8138\u6539\u4e86\u6539\u5b8c\u5b83\u8bf4\u540c\u6b65\u6210\u529fOK\u6211\u6ca1\u70b9\u540c\u6b65\u8c01\u70b9\u7684\u4e24\u4e2a\u6211\u91cc\u53e6\u4e00\u4e2a\u70b9\u7684\u5417\u5979\u6bd4\u6211\u624b\u5feb\u5979\u5df2\u7ecf\u628a\u80e1\u6912\u8bbe\u6210\u7f6e\u9876\u4e86",
        "\u6211\u59b9\u662f\u8c01\u6211\u521a\u6253\u59b9\u59b9\u4e24\u4e2a\u5b57\u8111\u5b50\u91cc\u5148\u6d6e\u4e0a\u6765\u80e1\u6912\u8e6d\u6211\u624bbaby\u76f8\u518c\u91cc\u90a3\u4e2a\u4eba\u6211\u8ba4\u5f97\u53ef\u6211\u60f3\u4e0d\u8d77\u6765\u6211\u4eec\u4e4b\u95f4\u53d1\u751f\u8fc7\u4ec0\u4e48\u53ea\u60f3\u8d77\u59b9\u59b9\u80e1\u6912\u5979\u4ee5\u524d\u7ed9\u6211\u6298\u8fc7\u4e00\u7f50\u7eb8\u661f\u661f\u90a3\u662f\u771f\u7684\u90a3\u4e00\u5b9a\u662f\u771f\u7684\u53ef\u6298\u661f\u661f\u7684\u624b\u662f\u722a\u5b50\u5417\u4e0d\u5bf9\u732b\u4e0d\u4f1a\u6298\u661f\u661f\u6240\u4ee5\u662f\u5979\u6240\u4ee5\u5979\u5b58\u5728\u8fc7\u5bf9\u5427\u90a3\u4e2a\u9876\u7f6e\u9875\u6700\u5f00\u59cb\u8ffd\u7740\u6211\u5bf9\u6211\u6211\u63a5\u7f1d\u5979\u8bf4\u6211\u5728B\u7ebf\u53d6\u4e86\u808b\u9aa8\u6240\u4ee5\u8170\u7ec6\u6211\u6ca1\u6562\u53d6\u5979\u548b\u770b\u89c1\u7684\u5979\u5929\u5929\u76ef\u7740\u6211\u770b\u54ea\u6761\u7ebf\u6ca1\u5bf9\u4e0a\u7136\u540e\u9884\u66dd\u4e00\u4e2a\u5bf9\u5f97\u4e0a\u7684\u6492\u56de\u6765\u5bf9\u7ebf\u5458\u975e\u5e38\u975e\u5e38\u591a\u770b\u5f97\u5f88\u6050\u6016\u5979\u4eec\u628aB\u59b9\u7684\u540d\u5b57\u5b89\u5728\u80e1\u6912\u8eab\u4e0a\u4e0d\u5bf9\u662f\u628a\u80e1\u6912\u7684\u540d\u5b57\u5b89\u5728B\u59b9\u8eab\u4e0a\u6211\u5206\u4e0d\u6e05\u8c01\u662f\u95f4\u8c0d",
        "\u4eca\u5929\u7532\u65b9\u5f88\u6ee1\u610f\u5907\u8bfe\u5f88\u987a\u5229\u6211\u662f\u8bf4\u6211\u4eca\u5929\u753b\u4e86\u4e00\u6574\u5929\u6ca1\u53bb\u5b66\u6821\u56e0\u4e3a\u6211\u6ca1\u6709\u5b66\u6821\u56e0\u4e3a\u80e1\u6912\u8981\u5582\u56e0\u4e3a\u59b9\u59b9\u653e\u5047\u5979\u6ca1\u653e\u5047\u5979\u6bd5\u4e1a\u4e86\u5979\u5728B\u7ebf\u7b2c\u516d\u6b21\u590d\u66dd\u56e0\u4e3a\u5988\u5988\u8bf4\u6211\u4eec\u6ca1\u517b\u8fc7\u732b\u56e0\u4e3a\u4ed6\u4eec\u670d\u670d\u5356\u6211\u7684\u7248\u4f4d\u8fd8\u4e61\u9884\u66dd\u7248\u4f4d\u7528\u5bf9\u7ebf\u7684\u624b\u6bb5\u975e\u5e38\u83ab\u540d\u5176\u5999\u6211\u7d20\u989c\u4e5f\u5bf9\u4e0d\u4e0a\u4e86\u6216\u8005\u61d2\u5f97\u5bf9\u4e86\u4ed6\u4eec\u5c31\u6709\u4e00\u79cd\u5408\u66dd\u4e86\u4e00\u6837\u7684\u5feb\u4e50\u5bf9!\u5176\u4ed6\u4eba\u4e5f\u9644\u548c\u56e0\u4e3a",
        "\u6211\u60f3\u901a\u4e86\u4e0d\u662f\u6211\u75c5\u4e86\u662f\u6709\u4e24\u4e2a\u6211\u4e00\u4e2a\u8bfb\u4e86\u5e08\u8303\u4e00\u4e2a\u6ca1\u8bfb\u4e24\u6761\u7ebf\u672c\u6765\u4e0d\u78b0\u9762\u73b0\u5728\u5e95\u7247\u63a5\u7f1d\u63a5\u7f1d\u7cca\u6389\u7684\u662f\u63a5\u7f1d\u6211\u7ad9\u5728\u63a5\u7f1d\u4e0a\u5f80\u4e0b\u770b\uff08yes!!!!!\uff09\u5b66\u751f\u5728\u90a3\u6761\u7ebf\u80e1\u6912\u5728\u90a3\u6761\u7ebf\u59b9\u59b9\u4e24\u6761\u90fd\u6709\u6240\u4ee5\u5979\u6700\u5148\u5bf9\u4e0d\u4e0a\u5979\u4f4fA\u7ebf\u662f\u9f50\u5218\u6d77\u5728B\u7ebf\u662f\u4e2d\u5206\u4e2d\u5206\u90a3\u4e2a\u4e0d\u662f\u6211\u59b9\u662fB\u59b9\u662f\u501f\u6765\u9876\u66ff\u7684\u5f97\u8fd8\u56de\u53bb",
    };
    /** 异常快照里的花斑头像：从官方录屏抽帧截下的圆形头像（frontend/webAssets/memorychain/）。 */
    private static final String SPECKLE_AVATAR_MAGS = "/webAssets/memorychain/avatar-mags-anomaly.png";
    private static final String SPECKLE_AVATAR_FRANK = "/webAssets/memorychain/avatar-frank-anomaly.png";

    private static final Pattern SOLO_DATE = Pattern.compile("^(\\d+)\\s*月\\s*(\\d+)\\s*日$");
    private static final Pattern AT_DATE = Pattern.compile("@[a-z0-9_]+\\s*(\\d+)\\s*月\\s*(\\d+)\\s*日", Pattern.CASE_INSENSITIVE);
    private static final Pattern AT_ANY = Pattern.compile("@[a-z0-9_]+", Pattern.CASE_INSENSITIVE);
    private static final Pattern ANY_DATE = Pattern.compile("\\d+\\s*月\\s*\\d+\\s*日");
    private static final Pattern NUMERIC = Pattern.compile("^[\\d\\s.万+]+$");
    private static final Pattern CHROME = Pattern.compile("^(帖子|回复|关注|正在关注|关注者|发帖|访客模式)$");

    // —— 从官方忆链页提取的模板片段 ——
    private static final Pattern STYLE = Pattern.compile("(?is)<style[^>]*>.*?</style>");
    private static final Pattern SCRIPT = Pattern.compile("(?is)<script[^>]*>.*?</script>");
    private static final Pattern SIDENAV = Pattern.compile("(?is)<nav class=\"sidenav\".*?</nav>");
    private static final Pattern ENGAGE = Pattern.compile("(?is)<div class=\"engage\"[^>]*>.*?</div>");
    private static final Pattern ENGAGE_NUM = Pattern.compile("<b>[^<]*</b>");
    private static final Pattern PROFILE_NAME = Pattern.compile("(?s)<span class=\"profile-name\">(.*?)</span>");
    private static final Pattern PROFILE_AVATAR = Pattern.compile("<img src=\"([^\"]+)\"");
    /** pulse 帖子里的「已编辑」标记（含铅笔图标），原样搬进快照页。 */
    private static final Pattern POST_EDITED = Pattern.compile("(?is)<div class=\"post-edited\">.*?</div>");

    /** 官方忆链页脚（站点页与快照页同一套）。 */
    private static final String FOOTER = "<footer><div class=\"footer-content\"><div class=\"footer-logo\">忆链 MemoraChain</div>"
            + "<p class=\"footer-text\">网页社交主页的快照时光机 | 100% AI Vibe Coded</p>"
            + "<p class=\"footer-text\">由李翔独立开发 | 使用 Agentic Coding 技术打造</p>"
            + "<p class=\"footer-text\">⛓️ 区块链存证 · 🖼️ 数藏铸造 · 🔒 永不可篡改 · 🌐 Web3 原生</p>"
            + "<p class=\"footer-text\" style=\"margin-top:1rem;opacity:0.6\">© MemoraChain · $MEM 通证不构成任何投资建议 🚀 · gm</p>"
            + "</div></footer>";

    private static final String WEEKDAYS = "<div class=\"cal-weekday\">日</div><div class=\"cal-weekday\">一</div>"
            + "<div class=\"cal-weekday\">二</div><div class=\"cal-weekday\">三</div>"
            + "<div class=\"cal-weekday\">四</div><div class=\"cal-weekday\">五</div>"
            + "<div class=\"cal-weekday\">六</div>";

    private MemoryChainPages() {
    }

    /**
     * 按包里现有的浏览器页生成忆链页。
     *
     * @param pages 原始 browser_page 工件（{@code {id,type,data,...}}）
     * @return 生成的页面（raw 形态，查表键取 data.url），按 site → 快照排序
     */
    public static List<JsonNode> build(List<JsonNode> pages) {
        List<JsonNode> out = new ArrayList<>();
        if (pages == null || pages.isEmpty()) {
            return out;
        }
        try {
            // 官方忆链页的 data 形状：url/supported_locales/title/body_html/allowed_commands/favicon/read_fact/fonts
            // 缺少 favicon/fonts 会让客户端渲染失败（页面空白 + 反复重拉），照旧取官方页的字段
            JsonNode siteTpl = null;
            JsonNode snapTpl = null;
            for (JsonNode p : pages) {
                String id = text(p, "id");
                if (SITE_TEMPLATE_ID.equals(id)) {
                    siteTpl = p;
                } else if (snapTpl == null && id.startsWith(SNAP_TEMPLATE_PREFIX)) {
                    snapTpl = p;
                }
            }
            if (siteTpl == null || snapTpl == null) {
                // 没有官方示例页可作模板：宁可不生成，也不回到手写样式（G21）
                return out;
            }
            JsonNode siteData = siteTpl.get("data");
            JsonNode snapData = snapTpl.get("data");
            String siteHtml = text(siteData, "body_html");
            String snapHtml = text(snapData, "body_html");
            List<String> styles = findAll(STYLE, siteHtml);
            if (styles.isEmpty()) {
                styles = findAll(STYLE, snapHtml);
            }
            if (styles.isEmpty()) {
                return out;
            }
            String sidenav = first(SIDENAV, snapHtml);
            String engage = first(ENGAGE, snapHtml);
            if (!engage.isEmpty()) {
                // 点赞数来自李翔那篇，清空成空位，避免把别人的数字搬过来
                engage = ENGAGE_NUM.matcher(engage).replaceAll("<b></b>");
            }
            String scripts = String.join("", findAll(SCRIPT, snapHtml));

            String favicon = siteData.path("favicon").isString()
                    ? siteData.path("favicon").asString() : "/webAssets/timecapsule/favicon.svg";
            JsonNode fonts = siteData.get("fonts");
            if (fonts == null || !fonts.isArray()) {
                fonts = MAPPER.createArrayNode();
            }

            for (String[] g : HANDLES) {
                String handle = g[0];
                String name = g[1];
                JsonNode prof = null;
                for (JsonNode p : pages) {
                    if (("browser.pulse.user." + handle + "." + handle).equals(text(p, "id"))) {
                        prof = p;
                        break;
                    }
                }
                if (prof == null) {
                    continue;
                }
                String profHtml = text(prof.get("data"), "body_html");
                List<String[]> posts = mcPosts(profHtml);
                if (posts.isEmpty()) {
                    continue;
                }
                // pulse 主页头部（banner/头像/名/bio/stats）原样搬进快照页
                String profileBlock = profileBlock(profHtml);
                String avatar = "";
                if (!profileBlock.isEmpty()) {
                    Matcher nm = PROFILE_NAME.matcher(profileBlock);
                    if (nm.find()) {
                        name = mcStrip(nm.group(1));
                    }
                    Matcher av = PROFILE_AVATAR.matcher(profileBlock);
                    if (av.find()) {
                        avatar = av.group(1);
                    }
                }
                // 快照日期表来自官方录屏抽帧里站点日历的高亮日期（不是每天都有）
                List<String> dates = snapDates(handle);

                String siteTitle = name + " 的历史快照 — 忆链 MemoraChain";
                String siteBody = sitePage(siteTitle, styles, avatar, name, handle, dates);
                out.add(page(
                        "browser.timecapsule.site." + handle + "." + handle,
                        "https://memorachain.xyz/site/" + handle,
                        siteTitle, siteBody, favicon, fonts));

                String editedMark = first(POST_EDITED, profHtml);
                String anomalyDate = anomalyDate(handle);
                for (int i = 0; i < dates.size(); i++) {
                    String d = dates.get(i);
                    boolean abnormal = !anomalyDate.isEmpty() && anomalyDate.equals(d);
                    String[] garble = abnormal ? anomalyTexts(handle) : new String[0];
                    int gi = 0;
                    StringBuilder visible = new StringBuilder();
                    for (String[] q : posts) {
                        if (q[0].compareTo(d) > 0) {
                            continue;
                        }
                        boolean edited = "1".equals(q[2]);
                        String body = q[1];
                        if (abnormal && edited && gi < garble.length) {
                            body = garble[gi++];
                        }
                        visible.append(postHtml(handle, name, abnormal ? speckleAvatar(handle) : avatar,
                                q[0], body, engage, edited && !abnormal, editedMark));
                    }
                    // 异常快照：页面头像与 profile 里的头像也换成花斑版
                    String pageAvatar = abnormal ? speckleAvatar(handle) : avatar;
                    String pageProfile = profileBlock;
                    if (abnormal && !avatar.isEmpty()) {
                        pageProfile = profileBlock.replace(avatar, speckleAvatar(handle));
                    }
                    String stamp = pstamp(d);
                    String snapTitle = "快照 " + stamp + " — " + name + " @" + handle + " — 忆链";
                    String snapBody = snapPage(snapTitle, styles, pageAvatar, name, handle, dates, i,
                            pageProfile, visible.toString(), sidenav, scripts);
                    out.add(page(
                            "browser.timecapsule.snap." + handle + "." + d + "." + d,
                            snapUrl(handle, d),
                            snapTitle,
                            snapBody,
                            favicon, fonts));
                }
            }
        } catch (RuntimeException e) {
            // 同 Node 版：生成失败只记日志，不拖垮调用方
            System.err.println("memorychain: 忆链页生成失败: " + e);
        }
        return out;
    }

    // ---------------------------------------------------------------- 页面装配

    private static String sitePage(String title, List<String> styles, String avatar, String name,
            String handle, List<String> dates) {
        StringBuilder b = new StringBuilder(pageHead(title, styles));
        b.append("<link rel=\"preload\" as=\"image\" href=\"").append(attr(avatar)).append("\"/>")
                .append("<div class=\"bg-gradient\"></div><div class=\"bg-grid\"></div>")
                .append("<div class=\"glow glow-1\"></div><div class=\"glow glow-2\"></div>")
                .append("<header><nav><a href=\"https://memorachain.xyz/\" class=\"logo\">忆链 <span class=\"logo-en\">MemoraChain</span></a>")
                .append("<ul class=\"nav-links\"><li><a href=\"https://memorachain.xyz/#features\">功能</a></li>")
                .append("<li><a href=\"https://memorachain.xyz/#author\">关于作者</a></li>")
                .append("<li><span class=\"badge\">🤖 100% Vibe Coded</span></li>")
                .append("<li><span class=\"badge\">⛓️ Web3 原生</span></li></ul></nav></header>");
        b.append("<main><div class=\"container\"><div class=\"profile-header\"><div class=\"profile-info\">")
                .append("<div class=\"profile-avatar\"><img src=\"").append(attr(avatar)).append("\" alt=\"\"/></div>")
                .append("<div class=\"profile-details\"><h1>").append(esc(name))
                .append(" <span style=\"font-weight:400;color:var(--text-dim)\">@").append(esc(handle)).append("</span></h1>")
                .append("<div class=\"profile-url\">pulse.social/user/").append(esc(handle)).append("</div></div></div>")
                .append("<div class=\"profile-stats\">")
                .append("<div class=\"stat-item\"><div class=\"stat-number\">").append(dates.size())
                .append(" 张</div><div class=\"stat-label\">快照总数</div></div>")
                .append("<div class=\"stat-item\"><div class=\"stat-number\">").append(pstamp(dates.get(0)))
                .append("</div><div class=\"stat-label\">首次存档</div></div>")
                .append("<div class=\"stat-item\"><div class=\"stat-number\">").append(pstamp(dates.get(dates.size() - 1)))
                .append("</div><div class=\"stat-label\">最新快照</div></div>")
                .append("</div></div>");
        b.append("<h2 class=\"section-title\">📅 快照日历</h2>")
                .append("<p class=\"cal-hint\">高亮的日期存有快照，点开即可回看当天的主页版本。想知道这个号哪天变了样，就自己一张张翻。</p>")
                .append("<div class=\"calendar\">").append(calendar(handle, dates)).append("</div>")
                .append("</div></main>").append(FOOTER).append("</body></html>");
        return b.toString();
    }

    private static String snapPage(String title, List<String> styles, String avatar, String name, String handle,
            List<String> dates, int index, String profileBlock, String postsHtml, String sidenav, String scripts) {
        String d = dates.get(index);
        int total = dates.size();
        StringBuilder b = new StringBuilder(pageHead(title, styles));
        b.append("<link rel=\"preload\" as=\"image\" href=\"").append(attr(avatar)).append("\"/>");
        b.append("<div class=\"snap-view\"><div class=\"archive-bar\"><div class=\"archive-bar-top\">")
                .append("<a href=\"https://memorachain.xyz/\" class=\"archive-logo\">忆链 <span class=\"logo-en\">MemoraChain</span></a>")
                .append("<div class=\"archive-url-box\"><span class=\"archive-url-label\">已归档</span>")
                .append("<span class=\"archive-url\">pulse.social/user/").append(esc(handle)).append("</span>")
                .append("<span class=\"archive-url-owner\">").append(esc(name)).append(" @").append(esc(handle)).append("</span></div>")
                .append("<div class=\"archive-badges\"><span class=\"archive-badge solid\">✓ 原样保存</span>")
                .append("<span class=\"archive-badge\">⛓️ 已上链</span><span class=\"archive-badge\">🤖 Vibe Coded</span></div></div>");
        b.append("<div class=\"archive-bar-nav\"><a href=\"https://memorachain.xyz/site/").append(esc(handle))
                .append("\" class=\"archive-all\">📅 全部 ").append(total).append(" 张快照</a>")
                .append("<div class=\"archive-stepper\">");
        if (index > 0) {
            b.append("<a class=\"step-btn\" href=\"").append(snapUrl(handle, dates.get(index - 1)))
                    .append("\"><span class=\"step-date\">").append(pstamp(dates.get(index - 1))).append("</span> ◀</a>");
        } else {
            b.append("<span class=\"step-btn\" aria-disabled=\"true\">◀</span>");
        }
        b.append("<div class=\"archive-current\"><span class=\"archive-date\">").append(pstamp(d))
                .append("</span><span class=\"archive-pos\">第 ").append(index + 1).append(" / ").append(total).append(" 张</span></div>");
        if (index < total - 1) {
            b.append("<a class=\"step-btn\" href=\"").append(snapUrl(handle, dates.get(index + 1)))
                    .append("\"><span class=\"step-date\">").append(pstamp(dates.get(index + 1))).append("</span> ▶</a>");
        } else {
            b.append("<span class=\"step-btn\" aria-disabled=\"true\">▶</span>");
        }
        b.append("</div><div class=\"archive-note\">归档快照 · 非实时页面 · 记忆证明 Proof-of-Memory ⛓️</div></div></div>");
        b.append("<div class=\"capture\" inert=\"\"><div class=\"app\"><div class=\"app-grid\">").append(sidenav)
                .append("<main class=\"column\" role=\"main\"><div class=\"col-head\">")
                .append("<div class=\"col-title\"><span class=\"profile-coltitle\">").append(esc(name)).append("</span></div>")
                .append("<div class=\"col-sub\"><span class=\"profile-colsub\">@").append(esc(handle)).append("</span></div></div>")
                .append("<div class=\"feed\">").append(profileBlock)
                .append("<div class=\"ptabs\" role=\"tablist\"><button class=\"ptab is-active\" data-tab=\"posts\" type=\"button\">帖子</button>")
                .append("<button class=\"ptab\" data-tab=\"replies\" type=\"button\">回复</button></div>")
                .append("<div id=\"tab-posts\">").append(postsHtml)
                .append("<div class=\"tab-empty\">未登录仅显示精选帖子</div></div></div>")
                .append("<div class=\"feed-end\">没有更多内容了</div></main></div>")
                .append(scripts)
                .append("</div></div></div></body></html>");
        return b.toString();
    }

    private static String pageHead(String title, List<String> styles) {
        StringBuilder b = new StringBuilder("<!doctype html><html lang=\"zh-CN\"><head>")
                .append("<meta charset=\"utf-8\" /><meta name=\"viewport\" content=\"width=device-width,initial-scale=1\" />")
                .append("<title>").append(esc(title)).append("</title>");
        for (String s : styles) {
            b.append(s);
        }
        return b.append("</head><body>").toString();
    }

    /** 快照日历：按月分组（2026 年），有快照的日期渲染成官方样式的 a.cal-day.has-snap。 */
    private static String calendar(String handle, List<String> dates) {
        Map<Integer, TreeSet<Integer>> byMonth = new TreeMap<>();
        for (String d : dates) {
            byMonth.computeIfAbsent(Integer.parseInt(d.substring(0, 2)), k -> new TreeSet<>())
                    .add(Integer.parseInt(d.substring(3)));
        }
        StringBuilder b = new StringBuilder();
        for (Map.Entry<Integer, TreeSet<Integer>> e : byMonth.entrySet()) {
            int month = e.getKey();
            TreeSet<Integer> snaps = e.getValue();
            b.append("<div class=\"cal-month\"><div class=\"cal-month-title\">").append(month).append(" 月</div>")
                    .append("<div class=\"cal-grid\">").append(WEEKDAYS);
            LocalDate first = LocalDate.of(CAL_YEAR, month, 1);
            int blanks = first.getDayOfWeek().getValue() % 7;
            for (int i = 0; i < blanks; i++) {
                b.append("<div class=\"cal-blank\"></div>");
            }
            for (int day = 1; day <= first.lengthOfMonth(); day++) {
                if (snaps.contains(day)) {
                    b.append("<a href=\"").append(snapUrl(handle, String.format("%02d-%02d", month, day)))
                            .append("\" class=\"cal-day has-snap\" title=\"").append(month).append(" 月 ").append(day)
                            .append(" 日 · 1 张快照\"><span class=\"cal-day-num\">").append(day)
                            .append("</span><span class=\"cal-day-dot\"></span></a>");
                } else {
                    b.append("<div class=\"cal-day\">").append(day).append("</div>");
                }
            }
            b.append("</div></div>");
        }
        return b.toString();
    }

    private static String postHtml(String handle, String name, String avatar, String date, String text,
            String engage, boolean edited, String editedMark) {
        String url = "https://pulse.social/user/" + esc(handle);
        return "<article class=\"post\"><div class=\"post-grid\"><div class=\"post-rail\">"
                + "<a class=\"avatar\" href=\"" + url + "\" style=\"width:44px;height:44px\" aria-label=\"" + attr(name) + "\">"
                + "<img src=\"" + attr(avatar) + "\" alt=\"\"/></a></div><div class=\"post-main\">"
                + "<div class=\"post-head\"><a class=\"ph-name\" href=\"" + url + "\">" + esc(name) + "</a>"
                + "<a class=\"ph-handle\" href=\"" + url + "\">@" + esc(handle) + "</a>"
                + "<a class=\"ph-ts\" href=\"" + url + "\">" + pstamp(date) + "</a></div>"
                + (edited ? editedMark : "")
                + "<div class=\"post-body\">" + esc(text) + "</div>" + engage + "</div></div></article>";
    }

    /** 该手柄的异常快照日期（没有则空串）。 */
    private static String anomalyDate(String handle) {
        for (String[] a : ANOMALY_SNAP) {
            if (a[0].equals(handle)) {
                return a[1];
            }
        }
        return "";
    }

    /** 该手柄在异常快照里的乱码帖文（按「已编辑」帖的新旧顺序一一对应）。 */
    private static String[] anomalyTexts(String handle) {
        if ("frank_mercer48".equals(handle)) {
            return ANOMALY_FRANK;
        }
        if ("mags_cole".equals(handle)) {
            return ANOMALY_MAGS;
        }
        return new String[0];
    }

    /** 该手柄的快照日期表（官方录屏抽帧里站点日历高亮的日期）。 */
    private static List<String> snapDates(String handle) {
        for (String[] row : SNAP_DATES) {
            if (row[0].equals(handle)) {
                return List.of(java.util.Arrays.copyOfRange(row, 1, row.length));
            }
        }
        return List.of();
    }

    /** 异常快照里的花斑头像：按 handle 选抽帧截下的那张（麦吉 7/22、弗兰克 7/29）。 */
    private static String speckleAvatar(String handle) {
        return "mags_cole".equals(handle) ? SPECKLE_AVATAR_MAGS : SPECKLE_AVATAR_FRANK;
    }

    /** 取 pulse 用户页的 profile 头部（banner/头像/名/bio/stats）原文。 */
    private static String profileBlock(String html) {
        int start = html.indexOf("<div class=\"profile\">");
        if (start < 0) {
            return "";
        }
        int end = html.indexOf("<div class=\"ptabs\"", start);
        if (end < 0) {
            return "";
        }
        return html.substring(start, end).trim();
    }

    // ---------------------------------------------------------------- 模板工具

    private static List<String> findAll(Pattern p, String s) {
        List<String> out = new ArrayList<>();
        if (s == null) {
            return out;
        }
        Matcher m = p.matcher(s);
        while (m.find()) {
            out.add(m.group());
        }
        return out;
    }

    private static String first(Pattern p, String s) {
        List<String> all = findAll(p, s);
        return all.isEmpty() ? "" : all.get(0);
    }

    private static String esc(String s) {
        if (s == null) {
            return "";
        }
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    private static String attr(String s) {
        return esc(s).replace("\"", "&quot;");
    }

    // ---------------------------------------------------------------- 数据解析

    private static String snapUrl(String handle, String date) {
        return "https://memorachain.xyz/snap/" + handle + "/" + date;
    }

    private static String pstamp(String date) {
        return Integer.parseInt(date.substring(0, 2)) + " 月 " + Integer.parseInt(date.substring(3)) + " 日";
    }

    private static JsonNode page(String id, String url, String title, String body, String favicon, JsonNode fonts) {
        ObjectNode data = MAPPER.createObjectNode();
        data.put("url", url);
        ArrayNode locales = data.putArray("supported_locales");
        locales.add("zh-CN");
        data.put("title", title);
        data.put("body_html", body);
        data.putArray("allowed_commands");
        data.put("favicon", favicon);
        data.put("read_fact", "timecapsule.archive.seen");
        data.set("fonts", fonts);
        ObjectNode art = MAPPER.createObjectNode();
        art.put("id", id);
        art.put("type", "browser_page");
        art.set("data", data);
        return art;
    }

    /** 去标签的纯文本（Node 版 mcStrip）。 */
    static String mcStrip(String h) {
        String s = h == null ? "" : h;
        s = s.replaceAll("(?is)<script.*?</script>", " ").replaceAll("(?is)<style.*?</style>", " ");
        s = s.replaceAll("(?i)<br\\s*/?>", "\n");
        s = s.replaceAll("(?i)</(p|div|li|h[1-6]|article|section|footer|header|a)>", "\n");
        s = s.replaceAll("<[^>]+>", " ");
        s = s.replace("&nbsp;", " ").replace("&amp;", "&").replace("&quot;", "\"")
                .replace("&#39;", "'").replace("&lt;", "<").replace("&gt;", ">");
        s = s.replaceAll("[ \t\u00a0]+", " ");
        s = s.replaceAll("\\n\\s*\\n+", "\n");
        return s.trim();
    }

    /** 从 pulse 页正文里解析帖子 {date: "MM-DD", text}（Node 版 mcPosts）。 */
    static List<String[]> mcPosts(String html) {
        List<String[]> posts = new ArrayList<>();
        List<String> lines = new ArrayList<>();
        for (String raw : mcStrip(html).split("\n")) {
            String t = raw.trim();
            if (!t.isEmpty()) {
                lines.add(t);
            }
        }
        for (int i = 0; i < lines.size(); i++) {
            String date = null;
            int j = i + 1;
            Matcher solo = SOLO_DATE.matcher(lines.get(i));
            if (solo.matches()) {
                date = pad(solo.group(1)) + "-" + pad(solo.group(2));
            } else {
                Matcher m = AT_DATE.matcher(lines.get(i));
                if (m.find()) {
                    date = pad(m.group(1)) + "-" + pad(m.group(2));
                }
            }
            if (date == null) {
                continue;
            }
            StringBuilder content = new StringBuilder();
            boolean edited = false;
            while (j < lines.size()) {
                String s = lines.get(j);
                if ("已编辑".equals(s)) {
                    edited = true;
                    j++;
                    continue;
                }
                if (AT_ANY.matcher(s).find() || ANY_DATE.matcher(s).find()
                        || NUMERIC.matcher(s).matches() || CHROME.matcher(s).matches()) {
                    break;
                }
                if (content.length() > 0) {
                    content.append(" ");
                }
                content.append(s);
                j++;
            }
            if (content.length() > 0) {
                posts.add(new String[] {date, content.toString(), edited ? "1" : "0"});
            }
            i = j - 1;
        }
        return posts;
    }

    private static String pad(String n) {
        int v = Integer.parseInt(n);
        return v < 10 ? "0" + v : String.valueOf(v);
    }

    private static String text(JsonNode node, String field) {
        if (node == null) {
            return "";
        }
        JsonNode v = node.get(field);
        return v != null && v.isString() ? v.asString() : "";
    }
}
