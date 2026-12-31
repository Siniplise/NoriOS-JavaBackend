package net.siniplise.noriosbackend.content;

import java.util.List;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * 「核验」彩蛋页（用户 m08870）。
 *
 * <p>世界包里 futurum-prize.verify-now.com 的领奖表单提交后走
 * {@code window.arcade.navigate('/verify')}，但包里从来没有 /verify 这张页——
 * 点提交只会看到「页面不存在」。这里补两张动态 browser_page：
 *
 * <ol>
 *   <li>{@code https://futurum-prize.verify-now.com/verify}：深色「正在核验…」，
 *       ~0.9 秒后用 arcade.navigate 跳到 B 站视频页；</li>
 *   <li>{@code https://www.bilibili.com/video/BV1GJ411x7h7}：标题「你 被 骗 了」，
 *       铺满整个内容区播放本地彩蛋视频 {@link #VIDEO_SRC}（由 LocalStaticHandler
 *       的 OVERRIDES 托管，不依赖外网；B 站在沙盒页里嵌播放器会被拦）。</li>
 * </ol>
 *
 * <p>两张页都是 {@code allowed_commands: []}，不读 fact、不写 fact；与忆链页
 * （{@link MemoryChainPages}）一样在 {@link ArtifactStore#from} 里注入，查找键走
 * data.url，页面可见性对 browser_page 不设事实门控，所以新号也点得到。
 */
public final class EasterEggPages {
    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    /** /verify 那张页的工件 id。 */
    static final String VERIFY_ID = "browser.verify_now.verify.egg";
    /** 领奖表单提交后跳转的地址。 */
    static final String VERIFY_URL = "https://futurum-prize.verify-now.com/verify";
    /** B 站视频页（BV1GJ411x7h7 = 【官方 MV】Never Gonna Give You Up - Rick Astley）。 */
    static final String VIDEO_ID = "browser.bilibili.video.bv1gj411x7h7";
    static final String VIDEO_URL = "https://www.bilibili.com/video/BV1GJ411x7h7";
    /** 本地彩蛋视频：classpath {@code static/egg/never-gonna-give-you-up.mp4}。 */
    static final String VIDEO_SRC = "/egg/never-gonna-give-you-up.mp4";

    private EasterEggPages() {
    }

    /** 注入用的两张 browser_page（raw 形态：{id, type, data}）。 */
    public static List<JsonNode> build() {
        return List.of(
                page(VERIFY_ID, VERIFY_URL, "\u6838\u9a8c\u4e2d \u2014 \u5f17\u56fe\u59c6\u5e74\u5ea6\u5171\u751f\u4f19\u4f34\u9886\u5956\u4e2d\u5fc3",
                        VERIFY_BODY),
                page(VIDEO_ID, VIDEO_URL, "\u4f60 \u88ab \u9a97 \u4e86", VIDEO_BODY));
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

    static final String VERIFY_BODY = "<!doctype html>\n<html lang=\"zh-CN\">\n<head>\n<meta charset=\"utf-8\">\n<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">\n<title>核验中 — 弗图姆年度共生伙伴领奖中心</title>\n<style>\n  * { box-sizing: border-box; }\n  html, body { margin: 0; padding: 0; height: 100%; }\n  body { background: #0a1220; color: #dbe7f5; font-family: \"Microsoft YaHei\", \"PingFang SC\", SimSun, sans-serif;\n         display: flex; align-items: center; justify-content: center; min-height: 100vh; }\n  .box { text-align: center; }\n  .ring { width: 46px; height: 46px; margin: 0 auto 18px; border-radius: 50%;\n          border: 3px solid rgba(255,255,255,.18); border-top-color: #5fb8ff; animation: spin .9s linear infinite; }\n  @keyframes spin { to { transform: rotate(360deg); } }\n  .t { font-size: 18px; letter-spacing: .08em; }\n  .s { margin-top: 8px; font-size: 12px; color: #7f93ad; letter-spacing: .12em; }\n</style>\n</head>\n<body>\n<div class=\"box\">\n  <div class=\"ring\"></div>\n  <div class=\"t\">正在核验，请稍候…</div>\n  <div class=\"s\">VERIFICATION IN PROGRESS</div>\n</div>\n<script>\n  setTimeout(function () {\n    try { window.arcade.navigate('https://www.bilibili.com/video/BV1GJ411x7h7'); } catch (e) {}\n  }, 900);\n</script>\n</body>\n</html>";

    static final String VIDEO_BODY = "<!doctype html>\n<html lang=\"zh-CN\">\n<head>\n<meta charset=\"utf-8\">\n<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">\n<title>你 被 骗 了</title>\n<style>\n  * { box-sizing: border-box; }\n  html, body { margin: 0; padding: 0; width: 100%; height: 100%; background: #000; overflow: hidden; }\n  #v { position: fixed; inset: 0; width: 100vw; height: 100vh; object-fit: contain; background: #000; }\n  #tag { position: fixed; left: 50%; top: 22px; transform: translateX(-50%); z-index: 2;\n         color: #fff; font: 700 24px/1 \"Microsoft YaHei\", \"PingFang SC\", SimSun, sans-serif;\n         letter-spacing: .5em; text-indent: .5em; text-shadow: 0 0 12px rgba(0,0,0,.95); pointer-events: none; }\n  #hint { position: fixed; left: 50%; bottom: 16px; transform: translateX(-50%); z-index: 2;\n          padding: 6px 14px; border-radius: 999px; background: rgba(0,0,0,.6); color: #cfd9e6;\n          font: 13px/1.4 \"Microsoft YaHei\", \"PingFang SC\", SimSun, sans-serif; }\n</style>\n</head>\n<body>\n<video id=\"v\" src=\"/egg/never-gonna-give-you-up.mp4\" playsinline controls autoplay preload=\"auto\"></video>\n<div id=\"tag\">你 被 骗 了</div>\n<div id=\"hint\">点击画面开始播放</div>\n<script>\n  (function () {\n    var v = document.getElementById('v');\n    var hint = document.getElementById('hint');\n    function play() {\n      var p = v.play();\n      if (p && p.catch) { p.then(function () { hint.style.display = 'none'; }).catch(function () { hint.style.display = 'block'; }); }\n    }\n    v.addEventListener('playing', function () { hint.style.display = 'none'; });\n    document.addEventListener('click', play);\n    play();\n    var fs = document.documentElement.requestFullscreen || document.documentElement.webkitRequestFullscreen;\n    if (fs) { try { var r = fs.call(document.documentElement); if (r && r.catch) { r.catch(function () {}); } } catch (e) {} }\n  })();\n</script>\n</body>\n</html>";
}
