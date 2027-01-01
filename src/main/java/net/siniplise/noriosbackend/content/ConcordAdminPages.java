package net.siniplise.noriosbackend.content;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * concord 后台（“墨匣”）14 张 browser_page（Q95，用户 m12564 卡片选 B 方案）。
 *
 * <p>concord.login.submit 登录成功后页面跳 `/admin`，但世界包里只有 concord 首页与登录页，
 * /admin 整片后台都不存在——输对密码也只会看到“页面不存在”。这里按离线存档的录像转录
 * （NoriOSNew/_arch/106_concord_admin_jack_diary.md 与 _arch/_video/concord_admin/preview/
 * 的 5 张完整静态产物）补 14 张页：仪表盘（/admin）、文章列表（/admin/posts）与
 * 12 篇文章（/admin/post/&lt;id&gt;）。页面 HTML 本体在 classpath `concord-admin/*.html`，
 * 样式内联、无外链，和彩蛋页（{@link EasterEggPages}）一样不读 fact、allowed_commands 为空。
 *
 * <p>4 篇（Day 1 / Day 27 / Day 78 / Day 79）的正文在离线存档里丢失，
 * 照旧实现的诚实标注留占位段（见 docs/OPEN_QUESTIONS.md Q95）。
 */
public final class ConcordAdminPages {
    private static final Logger log = LoggerFactory.getLogger(ConcordAdminPages.class);
    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    /** concord 世界的域名（与世界包里 concord 页一致）。 */
    static final String BASE_URL = "https://concord-clinic.med";
    /** 文章页 id 顺序（与列表页一致）：78 Day 1 … 121 讣告。 */
    static final List<Integer> POST_IDS = List.of(78, 84, 90, 93, 97, 101, 104, 108, 111, 114, 117, 121);
    private static final Pattern TITLE = Pattern.compile("<title>(.*?)</title>", Pattern.DOTALL);
    private static final String RES_DIR = "concord-admin/";

    private ConcordAdminPages() {
    }

    /** 注入用的 14 张 browser_page（raw 形态：{id, type, data}）。 */
    public static List<JsonNode> build() {
        List<JsonNode> out = new ArrayList<>();
        add(out, "browser.concord.admin.dashboard", "/admin", "dashboard.html");
        add(out, "browser.concord.admin.posts", "/admin/posts", "posts.html");
        for (int postId : POST_IDS) {
            add(out, "browser.concord.admin.post." + postId, "/admin/post/" + postId,
                    "post-" + postId + ".html");
        }
        return out;
    }

    private static void add(List<JsonNode> out, String id, String path, String file) {
        String html = read(file);
        if (html == null) {
            log.warn("concord 后台页资源缺失，跳过：{}", RES_DIR + file);
            return;
        }
        out.add(page(id, BASE_URL + path, titleOf(html, id), html));
    }

    private static String read(String file) {
        try (InputStream in = ConcordAdminPages.class.getClassLoader()
                .getResourceAsStream(RES_DIR + file)) {
            if (in == null) {
                return null;
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            log.warn("concord 后台页读取失败：{}", RES_DIR + file, e);
            return null;
        }
    }

    private static String titleOf(String html, String fallback) {
        Matcher m = TITLE.matcher(html);
        return m.find() ? m.group(1).trim() : fallback;
    }

    private static JsonNode page(String id, String url, String title, String body) {
        ObjectNode data = MAPPER.createObjectNode();
        data.put("url", url);
        ArrayNode locales = data.putArray("supported_locales");
        locales.add("zh-CN");
        data.put("title", title);
        data.put("body_html", body);
        data.putArray("allowed_commands");
        ObjectNode art = MAPPER.createObjectNode();
        art.put("id", id);
        art.put("type", "browser_page");
        art.set("data", data);
        return art;
    }
}
