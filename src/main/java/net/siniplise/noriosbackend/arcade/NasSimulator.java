package net.siniplise.noriosbackend.arcade;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 寒月（韩越）家用 NAS 的模拟数据 —— 游戏内终端 ssh 剧情（旧 Node {@code nori_proxy.js handleNas} 的 Java 版）。
 *
 * <p>数据逐字搬自旧 Node 的 {@code NAS_HOSTS / NAS_MOTD / NAS_FILES}；路径语义也照旧：
 * 缺省与 {@code .}、{@code ~} 都归到根，反斜杠当斜杠，折叠多余的斜杠。
 *
 * <p>这里只放纯数据与路径运算；连通 / 下载事故事实记账在 {@link LocalArcadeWebSocket#nasCommand}。
 */
final class NasSimulator {

    private NasSimulator() {}

    /** 允许 ssh 的主机（去 [] 后小写匹配；带端口号一律拒绝）。 */
    static final List<String> HOSTS = List.of(
            "nas.hanyue.tech", "198.51.100.74", "ft-homenas", "2001:db8:f7c0::1a");

    /** 连通成功后的登录横幅（逐行打印）。 */
    static final String MOTD = String.join("\n",
            "FT-HOMENAS 4.2.1 （弗图姆 edge-cache 定制版）",
            "上次登录：周二，来自 10.31.8.6",
            "",
            "*** 个人设备，仅限授权用户。每晚自动备份。 ***");

    /** 连通事实：第一次成功 ssh 后补进会话。 */
    static final String CONNECTED_FACT = "nas.connected";

    /** ls 的目录项。{@code kind} 只有 {@code dir} / {@code file}。 */
    record Entry(String name, String kind) {}

    /** 文件；{@code binary} 为 true 时 {@code text} 为 null（只能 download，不能 cat）。 */
    record File(boolean binary, String text, long size, String downloadFact, String fileId, String error) {
        static File text(String text) {
            return new File(false, text, 0L, null, null, null);
        }

        static File binary(long size, String downloadFact, String fileId, String error) {
            return new File(true, null, size, downloadFact, fileId, error);
        }
    }

    private static final Map<String, File> FILES = files();

    private static Map<String, File> files() {
        Map<String, File> m = new LinkedHashMap<>();
        m.put("/README.txt", File.text(
                "备忘：记住 work/ 是工作的东西，personal/ 是我自己的。别把 personal/ 的东西同步到公司盘了\n又被安全主管骂了= =。"));
        m.put("/personal/日记.md", File.text(
                "2026-06-18  把公司的镜像 build 拿回来刷了，反代也顺手配好了，手痒。\n"
                        + "2026-07-02  把备份脚本改成增量（原来太慢）。\n"
                        + "2026-07-31  发现 work/ 里有三份不该出现在我这里的评估材料，先放着没动。\n"));
        m.put("/personal/photos/README.txt", File.text("家里的照片，不外传。"));
        m.put("/personal/homenas-backup.log", File.text(
                "[03:00:01] nightly-backup start\n"
                        + "[03:00:02] rsync /work -> /srv/backup/work  (3 files)\n"
                        + "[03:00:04] rsync /personal -> /srv/backup/personal  (5 files)\n"
                        + "[03:00:05] done.\n"));
        m.put("/work/deep-dive-consent-review.pdf",
                File.binary(99746L, "download.hanyue_consent", "file.hanyue_consent", null));
        m.put("/work/q3-forecast.xlsx", File.binary(18422L, null, null, "错误：设备或资源忙"));
        m.put("/work/standup-notes.txt", File.text(
                "周一 standup\n"
                        + "- edge-cache 镜像又刷了一版，构建机磁盘不够了\n"
                        + "- deep-dive 的评估复核我签了，法务那边还要看一遍\n"
                        + "- 别在群里贴内部盘的链接\n"));
        return Collections.unmodifiableMap(m);
    }

    /** 旧 Node 的 {@code NAS_ON}：环境变量 NORI_NAS=0/off/false 可关掉整个 NAS 剧情。 */
    static boolean enabled() {
        String v = System.getenv("NORI_NAS");
        if (v == null || v.isBlank()) {
            return true;
        }
        String s = v.trim().toLowerCase(Locale.ROOT);
        return !("0".equals(s) || "off".equals(s) || "false".equals(s));
    }

    /**
     * ssh / nas.connect 的主机是否允许连接。
     *
     * <p>照旧 Node：去掉方括号、转小写、取 {@code @} 后一段；写了端口号（{@code :443} 之类）一律拒绝；
     * 空主机拒绝；允许主机按「等于或包含」匹配。
     */
    static boolean hostAllowed(String rawHost) {
        if (!enabled()) {
            return false;
        }
        String raw = rawHost == null ? "" : rawHost.replace("[", "").replace("]", "").toLowerCase(Locale.ROOT);
        String host = raw.contains("@") ? raw.substring(raw.lastIndexOf('@') + 1) : raw;
        boolean withPort = host.matches(".*:\\d+$");
        String bare = withPort ? host.replaceAll(":\\d+$", "") : host;
        if (withPort || bare.isBlank()) {
            return false;
        }
        for (String h : HOSTS) {
            if (bare.equals(h) || bare.contains(h)) {
                return true;
            }
        }
        return false;
    }

    /** 规范化 NAS 路径（旧 Node {@code nasResolve}）。 */
    static String resolve(String raw) {
        String s = raw == null ? "" : raw.trim().replace('\\', '/');
        if (s.isEmpty() || ".".equals(s) || "~".equals(s)) {
            s = "/";
        }
        if (s.charAt(0) != '/') {
            s = "/" + s;
        }
        s = s.replaceAll("/+", "/");
        if (s.length() > 1) {
            s = s.replaceAll("/+$", "");
        }
        return s;
    }

    static String parent(String p) {
        int i = p.lastIndexOf('/');
        return i <= 0 ? "/" : p.substring(0, i);
    }

    static String base(String p) {
        return p.substring(p.lastIndexOf('/') + 1);
    }

    /** 列目录：目录在前、文件在后；不存在的目录返回空表（调用方再看 {@link #exists}）。 */
    static List<Entry> dirEntries(String p) {
        Set<String> dirs = new LinkedHashSet<>();
        List<Entry> files = new ArrayList<>();
        for (String k : FILES.keySet()) {
            if (k.equals(p)) {
                continue;
            }
            if (parent(k).equals(p)) {
                files.add(new Entry(base(k), "file"));
            } else if (k.startsWith("/".equals(p) ? "/" : p + "/")) {
                int start = "/".equals(p) ? 1 : p.length() + 1;
                String rest = k.substring(start);
                int slash = rest.indexOf('/');
                String seg = slash >= 0 ? rest.substring(0, slash) : rest;
                if (!seg.isEmpty()) {
                    dirs.add(seg);
                }
            }
        }
        List<Entry> out = new ArrayList<>();
        for (String d : dirs) {
            out.add(new Entry(d, "dir"));
        }
        out.addAll(files);
        return out;
    }

    /** 路径是否存在（根、任一目录，或某个文件）。 */
    static boolean exists(String p) {
        return "/".equals(p) || !dirEntries(p).isEmpty() || FILES.containsKey(p);
    }

    /** 精确取文件；没有返回 null。 */
    static File file(String p) {
        return FILES.get(p);
    }
}
