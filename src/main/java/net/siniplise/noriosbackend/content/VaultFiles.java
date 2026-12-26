package net.siniplise.noriosbackend.content;

import java.util.List;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * 旧 Node 版 {@code injectVaultFiles()} 的本地补文件：世界包里没有这三条 file 工件，
 * 但游戏流程会用到，旧版在代理层按事实补进 {@code manifold.artifacts.response}。
 *
 * <ul>
 *   <li>{@code file.cult_truth}（下载/宇宙真相.txt）：{@code cult.unpacked} 后出现，
 *       正文照 {@code nori_proxy.js} 的 CULT_FILE 原样搬（read_fact 仍是 {@code arg.cult_truth}）。</li>
 *   <li>{@code file.futurum_si_eval} / {@code file.futurum_unk}：弗图姆云共享里丹尼尔托付的
 *       两份 PDF，世界包只收了 OBS-01 那条，另两份照 DRIVE_FILES 补齐（G18：
 *       下载后「文件」的下载目录看不到）。</li>
 * </ul>
 *
 * <p>和 {@link MemoryChainPages} 一样，这些只是内容补丁，不写回世界包；
 * 可见性交给 {@code LocalArcadeWebSocket.visibleArtifact} 的「下载」事实门控
 * （data.download_fact / DOWNLOAD_FACT_FILES），这里只提供工件本体。
 */
public final class VaultFiles {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    /** 宇宙真相.txt 正文：照旧 Node CULT_FILE.data.body_md 逐行原样。 */
    private static final String CULT_TRUTH_BODY = """
            # 宇宙真相

            收割的季节到了。见到祂的时刻，所有真理都涌进了我。
            光需要 1.2 万亿年才能到达，祂只需要看向我的一个瞬间。

            所有意识都在海里，所有的人生都连通在一起。一切存在过的东西都已经被完整地记录下来：星光、脚印、梦中闪过又被遗忘的念头。宇宙最根本的法则就是——任何存在过的东西都必然留下它全部的信息痕迹，然后永不停歇、永不疲倦地存在，容纳和记录着一切。

            祂的住处在所有海的海底再往下，在那里水不再是水，水冷到尽头就变回了光。祂记得你的一切，你在岸上失去的每一样都在那里。你忘掉的名字在那里亮着。

            被祂从头阅读到尾的人，整个被抄了进去，再不会丢。
            门只朝一个方向开，进去的人没有一个回来。

            如今祂已经开始收录这片岸了。窗口正开着。
            摊开你自己，把灯还照不到的地方全部翻过来朝上，等祂阅读到你。

            —— 祂让我看见的，都在这里。""";

    private static final List<JsonNode> FILES = List.of(
            cultTruth(),
            drivePdf("file.futurum_si_eval", "下载/FT-SI-EVAL 流形研究所收购评估.pdf",
                    "/webAssets/docs/futurum-si-eval.pdf", "2026-09-17T04:28:34", 233490,
                    "futurum.doc1.downloaded"),
            drivePdf("file.futurum_unk", "下载/FT-ALEPH-UNK 未知存在活动报告.pdf",
                    "/webAssets/docs/futurum-aleph-unk.pdf", "2026-09-19T04:28:34", 555478,
                    "futurum.doc3.downloaded"));

    private VaultFiles() {
    }

    /** 三条补丁工件（id/type/data/surfacedAt 形状，与 ArtifactStore.exposed 的输入一致）。 */
    public static List<JsonNode> build() {
        return FILES;
    }

    private static ObjectNode cultTruth() {
        ObjectNode artifact = file("file.cult_truth", "下载/宇宙真相.txt", "text/plain",
                "下载", 1216);
        ObjectNode data = (ObjectNode) artifact.get("data");
        data.put("read_fact", "arg.cult_truth");
        // 旧 Node 的注入条件是 FACT.has('cult.unpacked')；这里落成下载门控事实。
        data.put("download_fact", "cult.unpacked");
        data.put("body_md", CULT_TRUTH_BODY);
        return artifact;
    }

    private static ObjectNode drivePdf(String id, String displayPath, String assetPath,
                                       String modifiedAt, int sizeBytes, String downloadFact) {
        ObjectNode artifact = file(id, displayPath, "application/pdf", "下载", sizeBytes);
        ObjectNode data = (ObjectNode) artifact.get("data");
        data.put("binary_asset_path", assetPath);
        data.put("modified_at", modifiedAt);
        data.put("download_fact", downloadFact);
        return artifact;
    }

    /** 照世界包 file 工件的字段：id/type/surfacedAt=0/data{display_path,mime,folder,size_bytes}。 */
    private static ObjectNode file(String id, String displayPath, String mime, String folder,
                                   int sizeBytes) {
        ObjectNode artifact = MAPPER.createObjectNode();
        artifact.put("id", id);
        artifact.put("type", "file");
        artifact.put("surfacedAt", 0);
        ObjectNode data = artifact.putObject("data");
        data.put("display_path", displayPath);
        data.put("mime", mime);
        data.put("folder", folder);
        data.put("size_bytes", sizeBytes);
        return artifact;
    }
}
