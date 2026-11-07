package net.siniplise.noriosbackend.content;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import net.siniplise.noriosbackend.config.ConfigLoader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;

/**
 * {@code GET /nori-world-gen} —— "世界代号"，给前端 {@code nori-fresh-start.js} 判断
 * 「服务器已经重置过」用。
 *
 * <h2>它到底在干什么</h2>
 * 世界包里有一个 {@code T0_ms}（这一局的起始时间戳）。**每次重置 ColdOpen 它都会变**。
 * 前端把上次见到的代号存在 localStorage；下次加载时比对：
 * <ul>
 *   <li>不一致 ⇒ 服务器换过世界 ⇒ 清掉浏览器的 localStorage / sessionStorage / IndexedDB /
 *       Cache Storage（含 sw 的 `arcade-assets-v1`）再刷新；</li>
 *   <li>一致 ⇒ 什么都不做。</li>
 * </ul>
 * 少了这个端点，前端会一直是"代号没变"，换局后浏览器里残留旧存档（
 * 已读状态、开着的标签页、窗口布局都在 localStorage 里）。
 *
 * <h2>为什么返回值允许是 0</h2>
 * 没配 {@code paths.worldPack}（或文件还没生成）时回 {@code gen:0}。
 * 前端的判据是"代号变了才清"，0 是个稳定值 ⇒ **不会误清**，只是重置后也不清。
 * 这比"配错路径就 500"安全：500 会让前端的 fetch 抛错，可能连着清库。
 *
 * <h2>为什么要按 mtime 缓存</h2>
 * 世界包是几 MB 的 JSON，正则扫一遍不便宜；而这个端点会被前端在启动时调用。
 * 只在文件 mtime 变化时重扫（与 Node 版的 {@code WORLD_GEN_CACHE} 同策略）。
 */
@RestController
@RequestMapping("/nori-world-gen")
public class WorldGenController {

    private static final Logger log = LoggerFactory.getLogger(WorldGenController.class);

    /** 世界包里的起始时间戳。Node 版用的就是这条正则。 */
    private static final Pattern T0 = Pattern.compile("\"T0_ms\"\\s*:\\s*(\\d+)");

    /** 读文件上限：正常世界包几 MB，超过这个尺寸说明路径指错了。 */
    private static final long MAX_BYTES = 64L * 1024 * 1024;

    private final ConfigLoader.Loaded loaded;

    /** mtime 缓存（文件没变就不重扫）。 */
    private volatile long cachedMtime;
    private volatile long cachedT0;
    private volatile boolean cached;

    /**
     * 装配用。★ 两个构造器必须给这个标 {@code @Autowired}，否则 Spring 不知道该用哪个
     * —— 这个项目已经因为同样的问题炸过两次上下文。
     */
    @org.springframework.beans.factory.annotation.Autowired
    public WorldGenController(org.springframework.beans.factory.ObjectProvider<ConfigLoader.Loaded> provider) {
        this(provider.getIfAvailable(ConfigLoader::load));
    }

    /** 测试用：直接给配置。 */
    public WorldGenController(ConfigLoader.Loaded loaded) {
        this.loaded = loaded;
    }

    /**
     * 世界代号。
     *
     * @return {@code {gen, t0, mt}} —— 与 Node 版同字段名（前端按这三个读）
     */
    @GetMapping(produces = MediaType.APPLICATION_JSON_VALUE)
    public Mono<Map<String, Object>> gen() {
        Map<String, Object> body = new LinkedHashMap<>();
        String configured = loaded.config().paths().worldPack();
        if (configured == null || configured.isBlank()) {
            body.put("gen", 0);
            body.put("t0", 0);
            body.put("mt", 0);
            body.put("note", "paths.worldPack 未配置，世界代号恒为 0（前端不会清档）");
            return Mono.just(body);
        }
        Path pack = Path.of(configured);
        if (!Files.isRegularFile(pack)) {
            body.put("gen", 0);
            body.put("t0", 0);
            body.put("mt", 0);
            body.put("note", "世界包不存在：" + pack);
            return Mono.just(body);
        }
        try {
            long mtime = Files.getLastModifiedTime(pack).toMillis();
            if (!cached || cachedMtime != mtime) {
                refresh(pack, mtime);
            }
            long t0 = cachedT0;
            body.put("gen", t0 != 0 ? t0 : mtime);
            body.put("t0", t0);
            body.put("mt", mtime);
        } catch (IOException e) {
            log.warn("world-gen: 读世界包失败（回 0，前端不会清档）: {}", e.toString());
            body.put("gen", 0);
            body.put("t0", 0);
            body.put("mt", 0);
            body.put("note", "读世界包失败：" + e.getMessage());
        }
        return Mono.just(body);
    }

    /** 重扫世界包（只在 mtime 变了时调用）。 */
    private void refresh(Path pack, long mtime) {
        long t0 = 0;
        try {
            if (Files.size(pack) <= MAX_BYTES) {
                String text = Files.readString(pack, StandardCharsets.UTF_8);
                Matcher m = T0.matcher(text);
                if (m.find()) {
                    try {
                        t0 = Long.parseLong(m.group(1));
                    } catch (NumberFormatException e) {
                        t0 = 0;
                    }
                }
            } else {
                log.warn("world-gen: 世界包超过 {} 字节，拒绝整份读入（路径指错了？）", MAX_BYTES);
            }
        } catch (IOException e) {
            log.warn("world-gen: 扫世界包失败: {}", e.toString());
        }
        cachedT0 = t0;
        cachedMtime = mtime;
        cached = true;
        log.info("world-gen: 世界包已载入 t0={} mt={}（{}）", t0, mtime, pack.getFileName());
    }

    /** 测试用：文件被改后强制重读。 */
    void invalidate() {
        cached = false;
        cachedMtime = 0;
        cachedT0 = 0;
    }

    /** 测试用：拿 mtime（避免测试里再读一次文件属性）。 */
    static long mtimeOf(Path pack) throws IOException {
        FileTime t = Files.getLastModifiedTime(pack);
        return t.toMillis();
    }
}
