package net.siniplise.noriosbackend.arcade;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import net.siniplise.noriosbackend.app.SessionRuntime;
import net.siniplise.noriosbackend.arcade.cartridge.CartridgeRegistry;
import net.siniplise.noriosbackend.content.ArtifactStore;
import net.siniplise.noriosbackend.content.WorldPack;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * 【G21】省钱喵（driftnet 证据提交器）：
 *
 * <ul>
 *   <li>{@code manifold.bounty.submit} 提交页面/文件 → 命中则发 {@code dirt.*} 事实并记进会话事实；
 *       没装扩展（事实里没有 {@code bounty.ext_installed}）一律不认（Rust {@code bounty_submit} 语义）。</li>
 *   <li>可提交的 browser_page 下发给前端时要补 {@code data-arcade-submit} 标记（前端靠它弹「发现可提交页面」），
 *       但不能就地改 ArtifactStore 里的共享节点。</li>
 * </ul>
 */
class LocalArcadeWebSocketBountyTest {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    private static final String PAGE_URL = "https://pulse.social/user/frank_mercer48";
    private static final String PAGE_ID = "browser.pulse.user.frank_mercer48.frank_mercer48";

    private static Path writePack(Path dir) throws Exception {
        ObjectNode root = MAPPER.createObjectNode();
        var pages = root.putArray("browser_pages");
        var page = pages.addObject();
        page.put("id", PAGE_ID);
        page.putObject("data").put("url", PAGE_URL)
                .put("body_html", "<html><body><p>frank</p></body></html>");
        var files = root.putArray("file_artifacts");
        var file = files.addObject();
        file.put("id", "file.daniel_retraction");
        file.put("type", "file");
        file.putObject("data").put("display_path", "下载/子午线邮报-撤稿往来.pdf").put("body_md", "撤稿往来");
        Path p = dir.resolve("pack.json");
        Files.writeString(p, MAPPER.writeValueAsString(root));
        return p;
    }

    private static JsonNode send(LocalArcadeWebSocket ws, String channel, ObjectNode payload, String requestId)
            throws Exception {
        ObjectNode frame = MAPPER.createObjectNode();
        frame.put("type", "event");
        frame.put("channel", channel);
        frame.put("cartridgeId", "manifold.web");
        frame.put("requestId", requestId);
        frame.set("payload", payload);
        List<String> out = new ArrayList<>();
        ws.handleEvent(frame, out::add);
        assertThat(out).hasSize(1);
        return MAPPER.readTree(out.get(0)).path("payload");
    }

    @Test
    @DisplayName("G21：省钱喵提交页面/文件 → 记账 dirt 事实；没装扩展一律不认")
    void bountySubmitGrantsDirtFacts(@TempDir Path dir) throws Exception {
        SessionRuntime runtime = new SessionRuntime("test");
        try {
            LocalArcadeWebSocket ws = new LocalArcadeWebSocket(new CartridgeRegistry(), runtime);
            ws.attachArtifacts(ArtifactStore.from(new WorldPack(writePack(dir)), "w"));

            // 没装扩展：提交也不发事实
            ws.resetFacts(Set.of());
            JsonNode noExt = send(ws, "manifold.bounty.submit",
                    MAPPER.createObjectNode().put("url", PAGE_URL), "r-0");
            assertThat(noExt.path("ok").asBoolean()).isFalse();

            // 装扩展：走真实记账路径，让会话事实里真的有 bounty.ext_installed
            // （handleEvent 末尾会把 ws 的 knownFacts 同步成会话事实，只改 ws 会被覆盖回去）
            runtime.acceptServerFact("bounty.ext_installed").get(5, TimeUnit.SECONDS);
            ws.resetFacts(Set.of("bounty.ext_installed"));
            JsonNode page = send(ws, "manifold.bounty.submit",
                    MAPPER.createObjectNode().put("url", PAGE_URL), "r-1");
            assertThat(page.path("ok").asBoolean()).isTrue();
            assertThat(page.path("fact").asString()).isEqualTo("dirt.frank");

            JsonNode file = send(ws, "manifold.bounty.submit",
                    MAPPER.createObjectNode().put("fileId", "file.daniel_retraction"), "r-2");
            assertThat(file.path("ok").asBoolean()).isTrue();
            assertThat(file.path("fact").asString()).isEqualTo("dirt.daniel");

            // 世界包里不存在的 url：不认
            JsonNode unknown = send(ws, "manifold.bounty.submit",
                    MAPPER.createObjectNode().put("url", "https://pulse.social/user/nobody"), "r-3");
            assertThat(unknown.path("ok").asBoolean()).isFalse();

            var snap = runtime.snapshot().get(5, TimeUnit.SECONDS);
            assertThat(snap.facts()).contains("dirt.frank", "dirt.daniel");
        } finally {
            runtime.close();
        }
    }

    @Test
    @DisplayName("G21：可提交的浏览器页下发时补 data-arcade-submit 标记，Store 里的共享节点不被改")
    void bountyPagesGetSubmitMark(@TempDir Path dir) throws Exception {
        SessionRuntime runtime = new SessionRuntime("test");
        try {
            LocalArcadeWebSocket ws = new LocalArcadeWebSocket(new CartridgeRegistry(), runtime);
            ArtifactStore store = ArtifactStore.from(new WorldPack(writePack(dir)), "w");
            ws.attachArtifacts(store);
            ws.resetFacts(Set.of("bounty.ext_installed"));

            ObjectNode req = MAPPER.createObjectNode();
            req.put("artifactType", "browser_page");
            JsonNode list = send(ws, "manifold.artifacts.request", req, "r-1");
            assertThat(list.path("ok").asBoolean()).isTrue();
            String listed = null;
            for (JsonNode a : list.path("artifacts")) {
                if (PAGE_ID.equals(a.path("id").asString())) {
                    listed = a.path("data").path("body_html").asString();
                }
            }
            assertThat(listed).as("列表里应该有 frank 的 pulse 页").isNotNull();
            assertThat(listed).contains("data-arcade-submit").contains("arcade-bounty-slot");

            ObjectNode fetchReq = MAPPER.createObjectNode();
            fetchReq.put("artifactType", "browser_page");
            fetchReq.put("lookup_key", PAGE_URL);
            JsonNode fetched = send(ws, "manifold.artifacts.fetch", fetchReq, "r-2");
            assertThat(fetched.path("ok").asBoolean()).isTrue();
            assertThat(fetched.path("artifact").path("data").path("body_html").asString())
                    .contains("data-arcade-submit");

            // 共享节点不被就地改
            String stored = store.fetch("browser_page", PAGE_URL).path("data").path("body_html").asString();
            assertThat(stored).doesNotContain("data-arcade-submit");
        } finally {
            runtime.close();
        }
    }
}
