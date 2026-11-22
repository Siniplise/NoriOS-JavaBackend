package net.siniplise.noriosbackend.persona.web;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import net.siniplise.noriosbackend.persona.state.PersonaState;
import net.siniplise.noriosbackend.persona.state.PersonaStore;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * {@link PersonaStateController} 的逐端点验证。
 *
 * <p>不启动 Spring：这批端点的全部风险都在<b>字段名与副作用</b>上（{@code AdminOpsController}
 * 直接按 {@code memories / act / prev / notesLen} 取值），不是路由。所以直接 new 控制器 +
 * 临时目录里的真 {@link PersonaStore}，断言"返回值"和"磁盘上真的变成什么"。
 *
 * <p>每个用例里的 JSON 字符串都是源实现 {@code n_llm.js} 的真实形状，
 * 不是我们这边臆想的（{@code state} v2、卡片的 id/summary/facts/entities/importance/emb）。
 */
class PersonaStateControllerTest {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    @TempDir
    Path dir;

    private PersonaStore store;
    private PersonaStateController controller;

    @BeforeEach
    void setUp() {
        // coalesceMs=0：落盘时机确定，测试不用 sleep
        store = new PersonaStore(dir.resolve("nori_llm_state.json"), 0);
        // llm=null ⇒ /segment 直接走兜底切分，测试不碰网络
        controller = new PersonaStateController(dir, store, null,
                "https://api.deepseek.com/v1", "deepseek-chat");
    }

    @AfterEach
    void tearDown() {
        store.close();
    }

    // ── 夹具 ────────────────────────────────────────────────────────────

    private Path stateFile() {
        return dir.resolve("nori_llm_state.json");
    }

    private void writeState(String json) throws IOException {
        Files.writeString(stateFile(), json, StandardCharsets.UTF_8);
        store.load();
    }

    private void writeStandardMemory(String text) throws IOException {
        Path file = dir.resolve("prompts").resolve("public").resolve("standard_memory.md");
        Files.createDirectories(file.getParent());
        Files.writeString(file, text, StandardCharsets.UTF_8);
    }

    private void writeSeed(String json) throws IOException {
        Files.writeString(dir.resolve("nori_seed_memories.json"), json, StandardCharsets.UTF_8);
    }

    private JsonNode disk() throws IOException {
        return MAPPER.readTree(Files.readString(stateFile(), StandardCharsets.UTF_8));
    }

    private static byte[] json(String raw) {
        return raw.getBytes(StandardCharsets.UTF_8);
    }

    private static JsonNode body(ResponseEntity<JsonNode> response) {
        assertThat(response.getBody()).isNotNull();
        return response.getBody();
    }

    /** 三张卡：两张提到水果，一张提到天气，用来验过滤。 */
    private static final String STATE_WITH_CARDS = """
            {"v":2,"turns":4,"act":1,"notes":"旧的标准记忆","card":"她记得你","digest":"d1",
             "memories":[
               {"id":"m1","turn":1,"summary":"他给了她一个苹果","facts":["苹果是红的","他很高兴"],
                "entities":["苹果"],"importance":0.8,"access":3},
               {"id":"m2","turn":2,"summary":"一起吃了香蕉","facts":["香蕉很甜"],"entities":["香蕉"],
                "importance":0.5,"access":1},
               {"id":"m3","turn":3,"summary":"外面在下雨","facts":["雨点敲窗"],"entities":["雨"],
                "importance":0.3,"access":0}
             ],
             "links":[{"a":"m1","b":"m2","type":"related","w":0.421}],
             "facts":[{"text":"他喜欢水果","at":1}],
             "log":[{"turn":3,"in":"你在吗","out":"在的"}],
             "gameLog":[{"at":1,"src":"script","beat":"b1","out":"嗯"}],
             "working":[{"u":"【剧情·b1】","a":"嗯","e":"neutral","at":1,"src":"script"}]}
            """;

    // ── GET ─────────────────────────────────────────────────────────────

    @Test
    @DisplayName("/state 返回的内存态与磁盘文件逐字段一致（含未知键）")
    void stateMatchesFile() throws IOException {
        writeState("""
                {"v":2,"turns":7,"act":2,"notes":"标准","card":"她记得你","digest":"很久以前",
                 "memories":[],"links":[],"facts":[],"moodAt":123,"gameMood":{"emo":"happy"}}
                """);

        JsonNode state = controller.state();

        assertThat(state.path("turns").asInt()).isEqualTo(7);
        assertThat(state.path("act").asInt()).isEqualTo(2);
        assertThat(state.path("card").asString()).isEqualTo("她记得你");
        assertThat(state.path("digest").asString()).isEqualTo("很久以前");
        // 源实现靠 Object.assign(fresh(), old) 带进来的未知键不能丢
        assertThat(state.path("moodAt").asInt()).isEqualTo(123);
        assertThat(state.path("gameMood").path("emo").asString()).isEqualTo("happy");
        // 文件里没给的键由 fresh() 补齐
        assertThat(state.path("v").asInt()).isEqualTo(2);
        assertThat(state.path("seeded").asBoolean()).isFalse();
    }

    @Test
    @DisplayName("/memories 不传参返回全量，q 只筛记忆卡（links/facts 原样）")
    void memoriesFiltersByQuery() throws IOException {
        writeState(STATE_WITH_CARDS);

        JsonNode all = controller.memories(null, null);
        assertThat(all.path("memories").size()).isEqualTo(3);
        assertThat(all.path("links").size()).isEqualTo(1);
        assertThat(all.path("facts").size()).isEqualTo(1);

        JsonNode apples = controller.memories("苹果", null);
        assertThat(apples.path("memories").size()).isEqualTo(1);
        assertThat(apples.path("memories").get(0).path("summary").asString()).isEqualTo("他给了她一个苹果");
        // 连边与事实照旧：只筛一半会让关系悬空
        assertThat(apples.path("links").size()).isEqualTo(1);
        assertThat(apples.path("facts").size()).isEqualTo(1);

        // facts 里命中也算（"香蕉很甜"）
        assertThat(controller.memories("甜", null).path("memories").size()).isEqualTo(1);
        // entities 命中也算
        assertThat(controller.memories(null, "雨").path("memories").size()).isEqualTo(1);
        // 没命中就是空数组，不是 500
        assertThat(controller.memories("葡萄", null).path("memories").size()).isZero();
    }

    @Test
    @DisplayName("/health 只报健康：memories 是数字、不带 notes 正文与日志")
    void healthReportsCountsOnly() throws IOException {
        writeState(STATE_WITH_CARDS);

        JsonNode health = controller.health();

        assertThat(health.path("ok").asBoolean()).isTrue();
        assertThat(health.path("service").asString()).isEqualTo("nori-persona-proxy");
        assertThat(health.path("v").asInt()).isEqualTo(2);
        assertThat(health.path("turns").asInt()).isEqualTo(4);
        assertThat(health.path("act").asInt()).isEqualTo(1);
        assertThat(health.path("memories").asInt()).isEqualTo(3);
        assertThat(health.path("memories").isNumber()).isTrue();
        assertThat(health.path("links").asInt()).isEqualTo(1);
        assertThat(health.path("recalls").asInt()).isEqualTo(4);
        assertThat(health.path("notesLen").asInt()).isEqualTo("旧的标准记忆".length());
        assertThat(health.path("stdFile").asString()).isEqualTo("standard_memory.md");
        assertThat(health.path("card").asString()).isEqualTo("她记得你");
        // 明细只能出现在 /state /memories
        assertThat(health.has("notes")).isFalse();
        assertThat(health.has("log")).isFalse();
        assertThat(health.path("memories").isArray()).isFalse();
    }

    @Test
    @DisplayName("/log 三个数组都在，缺 hubLog 时补空数组")
    void logReturnsThreeArrays() throws IOException {
        writeState(STATE_WITH_CARDS);

        JsonNode log = controller.log();

        assertThat(log.path("log").size()).isEqualTo(1);
        assertThat(log.path("gameLog").size()).isEqualTo(1);
        assertThat(log.path("hubLog").isArray()).isTrue();
        assertThat(log.path("hubLog").size()).isZero();
    }

    @Test
    @DisplayName("/hub-echo：没有 hub 数据源时如实报基线（cardChanged=false / clean=true）")
    void hubEchoReportsBaseline() throws IOException {
        writeState("""
                {"v":2,"turns":1,"card":"印象卡正文","digest":"摘要",
                 "working":[{"u":"a","a":"b"},{"u":"c","a":"d"},{"u":"e","a":"f"},{"u":"g","a":"h"},{"u":"i","a":"j"}]}
                """);

        JsonNode echo = controller.hubEcho();

        assertThat(echo.path("on").asBoolean()).isTrue();
        assertThat(echo.path("marks").size()).isEqualTo(2);
        assertThat(echo.path("marks").get(0).asString()).isEqualTo("【NoriOS 系统状态");
        JsonNode inner = echo.path("echo");
        assertThat(inner.path("seen").asInt()).isZero();
        assertThat(inner.path("lastSource").asString()).isEqualTo("none");
        assertThat(inner.path("routed").path("prompt").asInt()).isZero();
        assertThat(inner.path("totals").path("cardWrites").asInt()).isZero();
        // 启动时 cardBefore = cardNow = 指纹 ⇒ 既没变、也算 clean
        assertThat(inner.path("cardBefore").asString()).isEqualTo(inner.path("cardNow").asString());
        assertThat(inner.path("cardChanged").asBoolean()).isFalse();
        assertThat(inner.path("clean").asBoolean()).isTrue();
        // working 只取最后 4 条
        assertThat(echo.path("workingTail").size()).isEqualTo(4);
        assertThat(echo.path("card").asString()).isEqualTo("印象卡正文");
        assertThat(echo.path("digest").asString()).isEqualTo("摘要");
    }

    @Test
    @DisplayName("/segment 无 key 时按标点兜底切分，拼回去与原文一致；空文本给空数组")
    void segmentFallsBackToPunctuation() {
        JsonNode segs = controller.segment("天亮了。她抬起头。你回来了。").block();

        assertThat(segs).isNotNull();
        JsonNode array = segs.path("segments");
        assertThat(array.size()).isBetween(1, 4);
        StringBuilder joined = new StringBuilder();
        array.forEach(node -> joined.append(node.asString()));
        assertThat(joined.toString()).isEqualTo("天亮了。她抬起头。你回来了。");

        JsonNode empty = controller.segment("   ").block();
        assertThat(empty).isNotNull();
        assertThat(empty.path("segments").size()).isZero();
    }

    // ── POST：写路径 ─────────────────────────────────────────────────────

    @Test
    @DisplayName("/act 切幕、重读该幕标准记忆并同步落盘")
    void actSwitchesAndPersists() throws IOException {
        writeStandardMemory("她是 Nori，住在数据流里。\n");

        ResponseEntity<JsonNode> response = controller.act(json("{\"act\":2}"));

        assertThat(response.getStatusCode().value()).isEqualTo(200);
        JsonNode out = body(response);
        assertThat(out.path("ok").asBoolean()).isTrue();
        assertThat(out.path("act").asInt()).isEqualTo(2);
        assertThat(out.path("prev").asInt()).isZero();
        assertThat(out.path("file").asString()).isEqualTo("standard_memory.md");
        assertThat(out.path("notesLen").asInt()).isGreaterThan(0);

        // 落盘：不用等合并窗口，文件里必须已经是 2
        JsonNode onDisk = disk();
        assertThat(onDisk.path("act").asInt()).isEqualTo(2);
        assertThat(onDisk.path("notes").asString()).contains("她是 Nori");
        // 诊断产物也刷新了
        assertThat(Files.readString(dir.resolve("nori_memory.md"), StandardCharsets.UTF_8))
                .contains("Nori 的记忆");
    }

    @Test
    @DisplayName("/act 把 act clamp 到 0..99（999→99，-5→0，缺字段→0）")
    void actClampsOutOfRange() {
        assertThat(body(controller.act(json("{\"act\":999}"))).path("act").asInt()).isEqualTo(99);
        assertThat(body(controller.act(json("{\"act\":-5}"))).path("act").asInt()).isZero();
        assertThat(body(controller.act(json("{\"act\":\"abc\"}"))).path("act").asInt()).isZero();
        assertThat(body(controller.act(json("{}"))).path("act").asInt()).isZero();
    }

    @Test
    @DisplayName("/reset 回到新档并重装档初记忆")
    void resetReturnsToFresh() throws IOException {
        writeState(STATE_WITH_CARDS);
        writeSeed("""
                [{"summary":"她第一次睁眼看见的是数据流","facts":["数据流是蓝色的"],"importance":0.9,"nori":"curious"},
                 {"summary":"有人教她玩游戏","facts":["规则要一句一句说"]}]
                """);

        ResponseEntity<JsonNode> response = controller.reset();

        assertThat(response.getStatusCode().value()).isEqualTo(200);
        assertThat(body(response).path("ok").asBoolean()).isTrue();

        PersonaState state = store.state();
        assertThat(state.turns()).isZero();
        assertThat(state.card()).isEmpty();
        assertThat(state.digest()).isEmpty();
        assertThat(state.memories().size()).isEqualTo(2);
        assertThat(state.memories().get(0).path("summary").asString())
                .isEqualTo("她第一次睁眼看见的是数据流");
        // 档初记忆缺 importance 时按 0.6（源实现 it.importance == null ? 0.6）
        assertThat(state.memories().get(1).path("importance").asDouble()).isEqualTo(0.6);
        assertThat(disk().path("seeded").asBoolean()).isTrue();
        assertThat(disk().path("turns").asInt()).isZero();
    }

    @Test
    @DisplayName("/reload 重读磁盘上的 state 与标准记忆（外部改文件后能生效）")
    void reloadRereadsStateAndStandardMemory() throws IOException {
        writeState("{\"v\":2,\"turns\":1,\"notes\":\"旧的\"}");
        writeStandardMemory("新的标准记忆。\n");
        // 模拟 AdminOpsController.resetFacts()：外部把 facts 清空/改写后喊 reload
        Files.writeString(stateFile(), """
                {"v":2,"turns":9,"notes":"","memories":[],"facts":[{"text":"外部写入的事实","at":1}]}
                """, StandardCharsets.UTF_8);

        ResponseEntity<JsonNode> response = controller.reload();

        JsonNode out = body(response);
        assertThat(out.path("ok").asBoolean()).isTrue();
        assertThat(out.path("notesLen").asInt()).isGreaterThan(0);

        PersonaState state = store.state();
        assertThat(state.turns()).isEqualTo(9);                       // 重读了磁盘
        assertThat(state.facts().size()).isEqualTo(1);                // 外部改动生效
        assertThat(state.notes()).contains("新的标准记忆");            // 标准记忆也重读了
        assertThat(disk().path("notes").asString()).contains("新的标准记忆");
    }

    @Test
    @DisplayName("/seed 把 nori_seed_memories.json 逐条建卡并返回数量")
    void seedAddsCardsFromFile() throws IOException {
        writeState("{\"v\":2,\"turns\":2,\"memories\":[]}");
        writeSeed("[{\"summary\":\"A\",\"importance\":0.4},{\"summary\":\"B\"},{\"facts\":[\"没有 summary\"]}]");

        ResponseEntity<JsonNode> response = controller.seed();

        JsonNode out = body(response);
        assertThat(out.path("added").asInt()).isEqualTo(2);   // 第三条没有 summary 被跳过
        assertThat(out.path("memories").asInt()).isEqualTo(2);
        assertThat(disk().path("memories").size()).isEqualTo(2);
        // turn 传 0 时落到当前轮次（源实现 turn || S.turns）
        assertThat(store.state().memories().get(0).path("turn").asInt()).isEqualTo(2);
    }

    @Test
    @DisplayName("/flush 同步落盘（合并窗口里排着的改动立刻可见）")
    void flushWritesPendingChanges() throws IOException {
        writeState("{\"v\":2,\"turns\":1}");
        // 直接改内存而不走写端点：模拟热路径攒着的脏标记
        store.state().setCard("刚生成的印象卡");
        store.save();

        JsonNode out = body(controller.flush());

        assertThat(out.path("ok").asBoolean()).isTrue();
        assertThat(out.path("memories").asInt()).isZero();
        assertThat(disk().path("card").asString()).isEqualTo("刚生成的印象卡");
    }

    @Test
    @DisplayName("/game-note 记 gameLog 与 working，dropped 夹到 0..99")
    void gameNoteLogsTruncation() throws IOException {
        writeState("{\"v\":2,\"turns\":1}");

        ResponseEntity<JsonNode> response = controller.gameNote(json("{\"game\":\"codenames\",\"dropped\":150}"));

        JsonNode out = body(response);
        assertThat(out.path("ok").asBoolean()).isTrue();
        assertThat(out.path("game").asString()).isEqualTo("codenames");
        assertThat(out.path("dropped").asInt()).isEqualTo(99);
        assertThat(out.path("gameLogLen").asInt()).isEqualTo(1);

        JsonNode state = store.state().root();
        assertThat(state.path("gameLog").get(0).path("src").asString()).isEqualTo("speech-truncated");
        assertThat(state.path("gameLog").get(0).path("out").asString())
                .isEqualTo("（他退出「codenames」时，Nori 还有 99 句没说完就被打断了）");
        // working 里那条是下一轮 prompt 的来源，前缀是半角方括号
        assertThat(state.path("working").get(0).path("u").asString()).isEqualTo("[对局·codenames]");
        assertThat(state.path("working").get(0).path("src").asString()).isEqualTo("truncated");
        assertThat(out.path("working").asBoolean()).isTrue();
    }

    @Test
    @DisplayName("/nori-scriptline：transient 只进 gameLog；非 transient 进 working 并建长期记忆")
    void scriptLineHandlesTransientAndLongTerm() throws IOException {
        writeState("{\"v\":2,\"turns\":3,\"act\":1}");

        // 1) 重复播放的台词：只记日志，不进 prompt、不建卡
        JsonNode transientOut = body(controller.scriptLine(json("""
                {"beat":"开场","emotion":"happy","lines":["你回来啦。","坐吧。"],"transient":true}
                """)));
        assertThat(transientOut.path("ok").asBoolean()).isTrue();
        assertThat(transientOut.path("lines").asInt()).isEqualTo(2);
        assertThat(transientOut.path("working").asInt()).isZero();
        assertThat(transientOut.path("memAdded").asInt()).isZero();
        assertThat(transientOut.path("act").asInt()).isEqualTo(1);

        // 2) 剧情台词：进 working + 建一张 noriTag=script 的卡
        JsonNode out = body(controller.scriptLine(json("""
                {"beat":"停电","emotion":"fearful","lines":["灯灭了。"],"memory":"她第一次经历停电"}
                """)));
        assertThat(out.path("ok").asBoolean()).isTrue();
        assertThat(out.path("memory").asInt()).isEqualTo("她第一次经历停电".length());
        assertThat(out.path("working").asInt()).isEqualTo(1);
        assertThat(out.path("memAdded").asInt()).isEqualTo(1);

        JsonNode state = store.state().root();
        assertThat(state.path("memories").size()).isEqualTo(1);
        JsonNode card = state.path("memories").get(0);
        assertThat(card.path("summary").asString()).isEqualTo("她第一次经历停电");
        // nori 只有 {v, a, labels}（源实现的 vaObj 不写 tag，tag 只决定基准值）
        assertThat(card.path("nori").isObject()).isTrue();
        assertThat(card.path("nori").path("labels").isArray()).isTrue();
        assertThat(card.path("arg").path("kind").asString()).isEqualTo("script");
        assertThat(card.path("arg").path("beat").asString()).isEqualTo("停电");
        assertThat(card.path("entities").get(0).asString()).isEqualTo("停电");
        // gameLog 两条都在（transient 也记）
        assertThat(state.path("gameLog").size()).isEqualTo(3);
    }

    @Test
    @DisplayName("/nori-scriptline 两句都没有时返回 ok=false + no-content，HTTP 仍是 200")
    void scriptLineRejectsEmptyContent() {
        ResponseEntity<JsonNode> response = controller.scriptLine(json("{\"beat\":\"空的\"}"));

        assertThat(response.getStatusCode().value()).isEqualTo(200);
        JsonNode out = body(response);
        assertThat(out.path("ok").asBoolean()).isFalse();
        assertThat(out.path("reason").asString()).isEqualTo("no-content");
    }

    @Test
    @DisplayName("非法 JSON 请求体一律 400（源实现会静默当成空对象，/act 会误切到第 0 幕）")
    void badJsonIsRejected() {
        String broken = "{\"act\":";

        ResponseEntity<JsonNode> act = controller.act(json(broken));
        assertThat(act.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(body(act).path("ok").asBoolean()).isFalse();
        assertThat(body(act).path("error").asString()).isEqualTo("bad-json");

        ResponseEntity<JsonNode> note = controller.gameNote(json(broken));
        assertThat(note.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(body(note).path("error").asString()).isEqualTo("bad-json");

        ResponseEntity<JsonNode> line = controller.scriptLine(json(broken));
        assertThat(line.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(body(line).path("error").asString()).isEqualTo("bad-json");

        // 空体不是非法：源实现 JSON.parse('' || '{}') 走 {}，这里同样当 {}（act=0）
        ResponseEntity<JsonNode> empty = controller.act(null);
        assertThat(empty.getStatusCode().value()).isEqualTo(200);
        assertThat(body(empty).path("act").asInt()).isZero();
        // 非对象 JSON（数组）也不是非法，只是没有字段
        ResponseEntity<JsonNode> array = controller.act(json("[1,2]"));
        assertThat(array.getStatusCode().value()).isEqualTo(200);
        assertThat(body(array).path("act").asInt()).isZero();
    }
}
