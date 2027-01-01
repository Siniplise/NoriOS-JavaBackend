package net.siniplise.noriosbackend.arcade;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 工件通道 + facts 下发（B1/B2）的回归钉子。
 *
 * <p>两组断言各钉一件事：
 * <ul>
 *   <li><b>工件</b>：客户端发一条 {@code manifold.artifacts.request/fetch}（event 帧），
 *       能拿到世界包里的原始 JSON（含 {@code body_md/body_html} 这种被旧版丢掉的正文）。</li>
 *   <li><b>facts</b>：会话事实变化会产出一条真实的 {@code runtime_transition}
 *       （{@code patches=/facts}、{@code events=factEmitted/factRetracted}）与
 *       {@code manifold.facts.changed}，前端靠这两条重取窗口内容。</li>
 * </ul>
 */
class LocalArcadeWebSocketArtifactsTest {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    /** 一个最小世界包：四类工件 + 一页浏览器（元素没有 type，靠数组名认）。 */
    private static final String MINI_PACK = """
            {
              "world_id": "test-world",
              "mail_artifacts": [
                {"id": "mail.advisory", "type": "mail",
                 "data": {"subject": "咨询建议", "from": "advisory@beneath", "body_md": "**别开门**"},
                 "surfacedAt": 1790414911899},
                {"id": "mail.quiet", "type": "mail", "data": {"subject": "第二封", "body_md": "嗯"}}
              ],
              "file_artifacts": [
                {"id": "file.note_fragment", "type": "file",
                 "data": {"display_path": "/home/nori/note.txt", "folder": "home",
                          "body_md": "# 残页"}, "surfacedAt": 1}
              ],
              "signal_thread_artifacts": [
                {"id": "thread.daniel", "type": "signal_thread",
                 "data": {"thread_id": "thread.daniel", "title": "Daniel", "participants": ["daniel"]},
                 "surfacedAt": 1}
              ],
              "signal_message_artifacts": [
                {"id": "msg.daniel.1", "type": "signal_message",
                 "data": {"thread_id": "thread.daniel", "message_id": "m1", "body_md": "在吗"}}
              ],
              "browser_pages": [
                {"key": "https://beneath-all-seas.net/", "id": "browser.beneath.root",
                 "data": {"url": "https://beneath-all-seas.net/", "title": "Beneath",
                          "body_html": "<h1>海</h1>"}},
                {"key": "http://futurum-prize.verify-now.com/claim",
                 "id": "browser.futurum.claim",
                 "data": {"url": "https://futurum-prize.verify-now.com/claim", "title": "Claim",
                          "body_html": "<p>领奖</p>"}}
              ]
            }
            """;

    private static JsonNode json(String text) {
        return MAPPER.readTree(text);
    }

    private static LocalArcadeWebSocket wsWithPack(Path pack) {
        LocalArcadeWebSocket ws = new LocalArcadeWebSocket();
        ws.attachArtifacts(new net.siniplise.noriosbackend.content.WorldPack(pack));
        // 这个包的邮件都不在开局静态三封里（Q82 起 mail.advisory 也要 mail.advisory.unlocked）、
        // signal 线程也要登录才给：测试关心的是「正文不被丢」，所以显式把这些事实置上。
        ws.resetFacts(java.util.Set.of("mail.advisory.unlocked", "mail.quiet.unlocked", "signal_daniel.unlocked"));
        return ws;
    }

    private static Path writePack(Path dir) throws Exception {
        Path file = dir.resolve("mini_pack.json");
        Files.writeString(file, MINI_PACK);
        return file;
    }

    // ── 工件通道 ─────────────────────────────────────────────

    @Test
    @DisplayName("artifacts.request：四类工件都能取到，正文没被丢掉")
    void artifactRequestReturnsRawBodies(@TempDir Path dir) throws Exception {
        LocalArcadeWebSocket ws = wsWithPack(writePack(dir));
        List<String> out = new ArrayList<>();

        ws.handleEvent(json("""
                {"type":"event","channel":"manifold.artifacts.request","cartridgeId":"manifold.web",
                 "requestId":"r-1","payload":{"artifactType":"mail"}}
                """), out::add);

        assertThat(out).hasSize(1);
        JsonNode frame = json(out.get(0));
        assertThat(frame.path("type").asString()).isEqualTo("event");
        assertThat(frame.path("channel").asString()).isEqualTo("manifold.artifacts.response");
        // 回包必须带 cartridgeId：客户端的 RuntimeBinding.onEvent 按它过滤，丢了就超时
        assertThat(frame.path("cartridgeId").asString()).isEqualTo("manifold.web");
        assertThat(frame.path("requestId").asString()).isEqualTo("r-1");
        JsonNode payload = frame.path("payload");
        assertThat(payload.path("ok").asBoolean()).isTrue();
        assertThat(payload.path("artifacts")).hasSize(2);
        JsonNode mail = payload.path("artifacts").path(0);
        assertThat(mail.path("id").asString()).isEqualTo("mail.advisory");
        assertThat(mail.path("type").asString()).isEqualTo("mail");
        assertThat(mail.path("data").path("body_md").asString()).isEqualTo("**别开门**");
        assertThat(mail.path("surfacedAt").asLong()).isEqualTo(1790414911899L);
    }

    @Test
    @DisplayName("artifacts.request：browser_pages 靠数组名认类型，全文可读")
    void browserPagesInferredByFieldName(@TempDir Path dir) throws Exception {
        LocalArcadeWebSocket ws = wsWithPack(writePack(dir));
        List<String> out = new ArrayList<>();

        ws.handleEvent(json("""
                {"type":"event","channel":"manifold.artifacts.request","cartridgeId":"manifold.web",
                 "payload":{"artifactType":"browser_page"}}
                """), out::add);

        JsonNode artifacts = json(out.get(0)).path("payload").path("artifacts");
        // 包里 2 张 + ArtifactStore 注入的 2 张彩蛋页（EasterEggPages：/verify 与 B 站视频页，用户 m08870）
        // + concord 后台 14 张（ConcordAdminPages，Q95 用户卡片选 B 方案）
        assertThat(artifacts).hasSize(18);
        java.util.Set<String> ids = new java.util.HashSet<>();
        for (JsonNode a : artifacts) {
            ids.add(a.path("id").asString());
        }
        assertThat(ids).contains(
                "browser.verify_now.verify.egg",
                "browser.bilibili.video.bv1gj411x7h7",
                "browser.concord.admin.dashboard",
                "browser.concord.admin.posts",
                "browser.concord.admin.post.108");
        assertThat(artifacts.path(0).path("type").asString()).isEqualTo("browser_page");
        assertThat(artifacts.path(0).path("data").path("body_html").asString()).contains("海");
        // 内部查找键不进通道
        assertThat(artifacts.path(0).has("_lookup")).isFalse();
    }

    @Test
    @DisplayName("artifacts.fetch：id / url / 包里的 key 都能命中；没有则 404")
    void fetchByLookupKey(@TempDir Path dir) throws Exception {
        LocalArcadeWebSocket ws = wsWithPack(writePack(dir));

        JsonNode byId = fetch(ws, "mail", "mail.advisory");
        assertThat(byId.path("ok").asBoolean()).isTrue();
        assertThat(byId.path("artifact").path("id").asString()).isEqualTo("mail.advisory");

        JsonNode byKey = fetch(ws, "browser_page", "http://futurum-prize.verify-now.com/claim");
        assertThat(byKey.path("ok").asBoolean()).isTrue();
        assertThat(byKey.path("artifact").path("id").asString()).isEqualTo("browser.futurum.claim");

        JsonNode missing = fetch(ws, "mail", "mail.nope");
        assertThat(missing.path("ok").asBoolean()).isFalse();
        assertThat(missing.path("status").asInt()).isEqualTo(404);
    }

    private static List<String> fileIds(LocalArcadeWebSocket ws) {
        List<String> out = new ArrayList<>();
        ws.handleEvent(json("""
                {"type":"event","channel":"manifold.artifacts.request","cartridgeId":"manifold.web",
                 "requestId":"r-files","payload":{"artifactType":"file"}}
                """), out::add);
        List<String> ids = new ArrayList<>();
        for (JsonNode a : json(out.get(0)).path("payload").path("artifacts")) {
            ids.add(a.path("id").asString());
        }
        return ids;
    }

    private static JsonNode fetch(LocalArcadeWebSocket ws, String type, String key) {
        List<String> out = new ArrayList<>();
        ws.handleEvent(json("""
                {"type":"event","channel":"manifold.artifacts.fetch","cartridgeId":"manifold.web",
                 "requestId":"r-f","payload":{"artifactType":"%s","lookup_key":"%s"}}
                """.formatted(type, key)), out::add);
        return json(out.get(0)).path("payload");
    }

    @Test
    @DisplayName("G18：弗图姆云 doc1/doc3 与宇宙真相.txt 只在对应下载事实到位后进「下载」目录")
    void vaultFilesVisibleOnlyAfterDownloadFacts(@TempDir Path dir) throws Exception {
        LocalArcadeWebSocket ws = wsWithPack(writePack(dir));

        assertThat(fileIds(ws)).doesNotContain(
                "file.futurum_si_eval", "file.futurum_unk", "file.cult_truth");

        ws.syncFacts(Set.of("futurum.doc1.downloaded", "futurum.doc3.downloaded",
                "cult.unpacked"));

        assertThat(fileIds(ws)).contains(
                "file.futurum_si_eval", "file.futurum_unk", "file.cult_truth");
    }

    @Test
    @DisplayName("没装世界包时：请求照常应答，列表为空（不卡前端）")
    void emptyStoreStillAnswers() {
        LocalArcadeWebSocket ws = new LocalArcadeWebSocket();
        List<String> out = new ArrayList<>();

        ws.handleEvent(json("""
                {"type":"event","channel":"manifold.artifacts.request","cartridgeId":"manifold.web",
                 "payload":{"artifactType":"mail"}}
                """), out::add);

        JsonNode payload = json(out.get(0)).path("payload");
        assertThat(payload.path("ok").asBoolean()).isTrue();
        assertThat(payload.path("artifacts")).isEmpty();
    }

    // ── facts 下发（B1/B2）────────────────────────────────────

    @Test
    @DisplayName("B1/B2：facts 变化 → runtime_transition(/facts) + factEmitted + artifacts.invalidated")
    void syncFactsProducesRealTransition() {
        LocalArcadeWebSocket ws = new LocalArcadeWebSocket();
        List<String> broadcasts = new ArrayList<>();
        ws.outboxes.add(broadcasts::add);

        ws.syncFacts(Set.of("arg.cult_truth", "mail.advisory.read"));

        JsonNode transition = json(broadcasts.get(0));
        assertThat(transition.path("type").asString()).isEqualTo("runtime_transition");
        assertThat(transition.path("cartridgeId").asString()).isEqualTo("manifold.web");
        assertThat(transition.path("version").asLong()).isEqualTo(1L);
        JsonNode t = transition.path("transition");
        // Q65：cmd.type 不能是 system.setState——Nori.Web 桌面壳收到它会递增 jumpEpoch 重挂载整个壳
        // （boot-shroud 重播黑屏、app-install-runtime 重置后跳过 dock 安装进度条）。
        assertThat(t.path("cmd").path("type").asString()).isEqualTo("system.syncFacts");
        assertThat(t.path("patches")).hasSize(1);
        assertThat(t.path("patches").path(0).path("op").asString()).isEqualTo("replace");
        assertThat(t.path("patches").path(0).path("path").asString()).isEqualTo("/facts");
        JsonNode facts = t.path("patches").path(0).path("value");
        assertThat(facts.path("arg.cult_truth").asBoolean()).isTrue();
        assertThat(facts.path("mail.advisory.read").asBoolean()).isTrue();
        assertThat(t.path("events")).hasSize(2);
        assertThat(t.path("events").path(0).path("type").asString()).isEqualTo("factEmitted");
        assertThat(t.path("events").path(0).path("version").asLong()).isEqualTo(1L);

        // syncFacts 不再广播 facts.changed：前端每帧都按类型/全量重拉工件，
        // 第 3 帧改为 manifold.artifacts.invalidated{reason}（见 LocalArcadeWebSocket.syncFacts）。
        assertThat(broadcasts).hasSize(3);
        JsonNode invalidated = json(broadcasts.get(2));
        assertThat(invalidated.path("channel").asString()).isEqualTo("manifold.artifacts.invalidated");
        assertThat(invalidated.path("cartridgeId").asString()).isEqualTo("manifold.web");
        // arg.cult_truth 解锁 file（见 ArtifactHooks.ART_SIGNAL_HOOK）
        assertThat(invalidated.path("payload").path("reason").asString()).contains("file");
    }

    @Test
    @DisplayName("facts 集合没变就不发帧；事实撤回发 factRetracted")
    void syncFactsIsIdempotentAndRetracts() {
        LocalArcadeWebSocket ws = new LocalArcadeWebSocket();
        List<String> broadcasts = new ArrayList<>();
        ws.outboxes.add(broadcasts::add);

        ws.syncFacts(Set.of("a"));
        int afterFirst = broadcasts.size();
        ws.syncFacts(Set.of("a"));
        assertThat(broadcasts).hasSize(afterFirst);

        int beforeRetract = broadcasts.size();
        ws.syncFacts(Set.of("b"));
        // 撤回/新增不再走 facts.changed，而是 transition.events 里的 factRetracted / factEmitted
        JsonNode transition = json(broadcasts.get(beforeRetract));
        assertThat(transition.path("type").asString()).isEqualTo("runtime_transition");
        JsonNode events = transition.path("transition").path("events");
        boolean retractedA = false;
        boolean emittedB = false;
        for (JsonNode ev : events) {
            if ("factRetracted".equals(ev.path("type").asString())
                    && "a".equals(ev.path("fact").asString())) {
                retractedA = true;
            }
            if ("factEmitted".equals(ev.path("type").asString())
                    && "b".equals(ev.path("fact").asString())) {
                emittedB = true;
            }
        }
        assertThat(retractedA).as("a 被撤回记进 factRetracted").isTrue();
        assertThat(emittedB).as("b 被新增记进 factEmitted").isTrue();
    }

    @Test
    @DisplayName("world_joined 的 manifold.web 快照带上已同步的 facts")
    void worldJoinedCarriesFacts() {
        LocalArcadeWebSocket ws = new LocalArcadeWebSocket();
        ws.outboxes.add(s -> { });
        ws.syncFacts(Set.of("arg.cult_truth"));

        JsonNode wj = ws.worldJoined("grant-1");
        JsonNode facts = null;
        for (JsonNode mounted : wj.path("world").path("mountedCartridges")) {
            if ("manifold.web".equals(mounted.path("cartridgeId").asString())) {
                facts = mounted.path("runtimes").path(0).path("state").path("facts");
            }
        }
        assertThat(facts).isNotNull();
        assertThat(facts.path("arg.cult_truth").asBoolean()).isTrue();
    }

    // ── G19：signal 解锁批次按世界包时间轴，不按墙钟 ─────────────────

    /** 世界里 signal 时间轴在 2026-09-26，墙钟已是 2026-12-26；按 now 当批次会把死信/附件全放出来。 */
    private static final String G19_PACK = """
            {
              "world_id": "test-world",
              "signal_thread_artifacts": [
                {"id": "thread.daniel", "type": "signal_thread",
                 "data": {"thread_id": "daniel", "title": "Daniel"}, "surfacedAt": 1000}
              ],
              "signal_message_artifacts": [
                {"id": "msg.daniel.1", "type": "signal_message",
                 "data": {"thread_id": "daniel", "message_id": "m1", "body_md": "在吗"}, "surfacedAt": 1000},
                {"id": "signal.daniel.dm1", "type": "signal_message",
                 "data": {"thread_id": "daniel", "message_id": "dm1", "body_md": "本账户已转为 OpenFlaw 托管"}, "surfacedAt": 9000000},
                {"id": "signal.daniel.file", "type": "signal_message",
                 "data": {"thread_id": "daniel", "message_id": "file", "kind": "file", "body_md": ""}, "surfacedAt": 9100000}
              ]
            }
            """;

    private static List<String> signalMessageIds(Path dir, Set<String> facts) throws Exception {
        Path file = dir.resolve("g19_pack.json");
        Files.writeString(file, G19_PACK);
        LocalArcadeWebSocket ws = new LocalArcadeWebSocket();
        ws.attachArtifacts(new net.siniplise.noriosbackend.content.WorldPack(file));
        ws.resetFacts(facts);
        List<String> out = new ArrayList<>();
        ws.handleEvent(json("""
                {"type":"event","channel":"manifold.artifacts.request","cartridgeId":"manifold.web",
                 "requestId":"r-g19","payload":{"artifactType":"signal_message"}}
                """), out::add);
        List<String> ids = new ArrayList<>();
        for (JsonNode a : json(out.get(0)).path("payload").path("artifacts")) {
            ids.add(a.path("id").asString());
        }
        return ids;
    }

    @Test
    @DisplayName("G19：登录只放出批次内消息；死信要 daniel.deadman.delivered，附件要 daniel.evidence_unlocked")
    void signalBatchUsesPackTimelineNotWallClock(@TempDir Path dir) throws Exception {
        // 批次 = 最小 surfacedAt(1000) + 5 分钟 = 301000；dm1(9000000) 不在批内
        assertThat(signalMessageIds(dir, Set.of("signal_daniel.unlocked")))
                .contains("msg.daniel.1")
                .doesNotContain("signal.daniel.dm1", "signal.daniel.file");

        // 死信只认 daniel.deadman.delivered，且只放 dm1（不放同线程其它晚到消息）
        assertThat(signalMessageIds(dir, Set.of("signal_daniel.unlocked", "daniel.deadman.delivered")))
                .contains("msg.daniel.1", "signal.daniel.dm1")
                .doesNotContain("signal.daniel.file");

        // 核验通过后丹尼尔线程的托付附件可见
        assertThat(signalMessageIds(dir, Set.of("signal_daniel.unlocked", "daniel.evidence_unlocked")))
                .contains("signal.daniel.file");
    }

    // ── G22：读档/登出/换账号后 facts 投影必须进 manifold.web 的 state ─────────

    private static JsonNode manifoldFacts(JsonNode wj) {
        for (JsonNode mounted : wj.path("world").path("mountedCartridges")) {
            if ("manifold.web".equals(mounted.path("cartridgeId").asString())) {
                return mounted.path("runtimes").path(0).path("state").path("facts");
            }
        }
        return null;
    }

    @Test
    @DisplayName("G22：resetFacts 把读档的 facts 一起写进 manifold.web 快照（不等 syncFacts）")
    void resetFactsProjectsIntoWorldSnapshot() {
        LocalArcadeWebSocket ws = new LocalArcadeWebSocket();
        ws.outboxes.add(s -> { });
        ws.resetFacts(Set.of("system.repaired", "mail.help.read"));

        JsonNode facts = manifoldFacts(ws.worldJoined("grant-1"));
        assertThat(facts).isNotNull();
        assertThat(facts.path("system.repaired").asBoolean()).isTrue();
        assertThat(facts.path("mail.help.read").asBoolean()).isTrue();
    }

    @Test
    @DisplayName("G22：knownFacts 已是新集合但 state 还是空的，syncFacts 仍把 facts 补进 state")
    void syncFactsRepairsStaleStateEvenWhenKnownFactsMatch() throws Exception {
        LocalArcadeWebSocket ws = new LocalArcadeWebSocket();
        List<String> broadcasts = new ArrayList<>();
        ws.outboxes.add(broadcasts::add);
        ws.resetFacts(Set.of());

        // 模拟旧行为留下的错位：knownFacts 已是 73 条，state.facts 还是空的。
        java.lang.reflect.Field kf = LocalArcadeWebSocket.class.getDeclaredField("knownFacts");
        kf.setAccessible(true);
        kf.set(ws, Set.of("system.repaired"));

        ws.syncFacts(Set.of("system.repaired"));

        assertThat(broadcasts).as("state 与 knownFacts 错开时要真的补发 transition").isNotEmpty();
        JsonNode facts = manifoldFacts(ws.worldJoined("grant-1"));
        assertThat(facts.path("system.repaired").asBoolean()).isTrue();
    }

    @Test
    @DisplayName("G22：resetFacts 会广播一份新 facts 的 transition（WS 先连上、openWorld 后完成也不丢）")
    void resetFactsBroadcastsTransition() throws Exception {
        LocalArcadeWebSocket ws = new LocalArcadeWebSocket();
        List<String> broadcasts = new ArrayList<>();
        ws.outboxes.add(broadcasts::add);

        ws.resetFacts(Set.of("system.repaired", "mail.help.read"));

        JsonNode transition = null;
        for (String frame : broadcasts) {
            JsonNode node = json(frame);
            if ("runtime_transition".equals(node.path("type").asString())) {
                transition = node;
                break;
            }
        }
        assertThat(transition).as("resetFacts 后要广播 runtime_transition").isNotNull();
        String text = transition.toString();
        assertThat(text).contains("system.repaired").contains("mail.help.read");
        JsonNode facts = manifoldFacts(ws.worldJoined("grant-1"));
        assertThat(facts.path("system.repaired").asBoolean()).isTrue();
    }
}
