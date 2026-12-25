package net.siniplise.noriosbackend.arcade.cartridge;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/** {@code chat} 卡带状态机（对齐 Nori.Web Rust 版）：玩家消息、分块回复、音频游标揭示、切文本模式。 */
class ChatEngineTest {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    private static final String OP = "op-1";
    private static final String MSG = "msg-1";

    private final ChatEngine engine = new ChatEngine();

    private static ObjectNode cmd(String type) {
        ObjectNode cmd = MAPPER.createObjectNode();
        cmd.put("type", type);
        return cmd;
    }

    private static ObjectNode ingestBlock(String op, String msg, int blockId, String content, boolean speech) {
        ObjectNode cmd = cmd("ingestBlock");
        cmd.put("operationId", op);
        cmd.put("messageId", msg);
        cmd.put("blockId", blockId);
        cmd.put("content", content);
        cmd.put("blockType", "text");
        cmd.put("isSpeech", speech);
        return cmd;
    }

    private static ObjectNode audio(String type, String op, int blockId) {
        ObjectNode cmd = cmd(type);
        cmd.put("operationId", op);
        cmd.put("blockId", blockId);
        return cmd;
    }

    @Test
    @DisplayName("初始 state 与 Rust 对齐：operations 是对象，turn 带 operationId/outcome")
    void initialState() {
        ObjectNode state = engine.initialState();
        assertThat(state.path("operations").isObject()).isTrue();
        assertThat(state.path("nextMessageId").asInt()).isEqualTo(1);
        assertThat(state.path("turn").path("operationId").isNull()).isTrue();
        assertThat(state.path("turn").path("phase").asString()).isEqualTo("idle");
        assertThat(state.path("turn").path("outcome").isNull()).isTrue();
        assertThat(state.path("presentationMode").asString()).isEqualTo("audio");
        assertThat(state.path("lines").isArray()).isTrue();
        assertThat(state.path("lines")).isEmpty();
    }

    @Test
    @DisplayName("playerMessage：清洗文本、落 lines、nextMessageId 前进、回执带 messageId")
    void playerMessageCommits() {
        ObjectNode state = engine.initialState();
        ObjectNode cmd = cmd("playerMessage");
        cmd.put("text", " 在吗\n 回来啦  ");

        CartridgeEngine.ApplyResult out = engine.reduce(state, "player", cmd);

        assertThat(out.state().path("lines")).hasSize(1);
        ObjectNode line = (ObjectNode) out.state().path("lines").get(0);
        assertThat(line.path("type").isMissingNode()).isTrue();
        assertThat(line.path("sender").asString()).isEqualTo("player");
        assertThat(line.path("messageId").asString()).isEqualTo("msg_1");
        assertThat(line.path("content").asString()).isEqualTo("在吗 回来啦");
        assertThat(out.state().path("nextMessageId").asInt()).isEqualTo(2);
        assertThat(out.result().path("messageId").asString()).isEqualTo("msg_1");
        assertThat(out.events()).hasSize(1);
        assertThat(out.events().get(0).path("type").asString()).isEqualTo("player_message");
    }

    @Test
    @DisplayName("playerMessage 超过 100 个码点会被拒")
    void playerMessageTooLong() {
        ObjectNode state = engine.initialState();
        ObjectNode cmd = cmd("playerMessage");
        cmd.put("text", "啊".repeat(101));
        assertThatThrownBy(() -> engine.reduce(state, "player", cmd))
                .isInstanceOf(CartridgeEngine.CommandRejected.class);
    }

    @Test
    @DisplayName("audio 模式：ingestBlock 先挂起，audioStarted 才揭示文字，audioDone 才推进 presented")
    void audioModeRevealsOnAudioStarted() {
        ObjectNode state = engine.initialState();

        ObjectNode started = cmd("operationStarted");
        started.put("operationId", OP);
        CartridgeEngine.ApplyResult out = engine.reduce(state, "agent", started);
        state = out.state();
        assertThat(state.path("turn").path("phase").asString()).isEqualTo("executing");

        out = engine.reduce(state, "agent", ingestBlock(OP, MSG, 0, "第一句。", true));
        state = out.state();
        assertThat(out.events()).isEmpty();
        assertThat(state.path("lines")).isEmpty();

        out = engine.reduce(state, "player", audio("audioStarted", OP, 0));
        state = out.state();
        assertThat(state.path("lines")).hasSize(1);
        ObjectNode line = (ObjectNode) state.path("lines").get(0);
        assertThat(line.path("content").asString()).isEqualTo("第一句。");
        assertThat(line.path("sender").asString()).isEqualTo("agent");
        assertThat(line.path("blockId").asInt()).isEqualTo(0);
        assertThat(line.path("isSpeech").asBoolean()).isTrue();
        assertThat(line.path("messageId").asString()).isEqualTo(MSG);
        assertThat(out.events().get(0).path("type").asString()).isEqualTo("agent_message");

        ObjectNode second = ingestBlock(OP, MSG, 1, "第二句。", true);
        out = engine.reduce(state, "agent", second);
        state = out.state();
        assertThat(state.path("lines")).hasSize(1);

        out = engine.reduce(state, "player", audio("audioDone", OP, 0));
        state = out.state();
        assertThat(state.path("lines")).hasSize(1);

        out = engine.reduce(state, "player", audio("audioStarted", OP, 1));
        state = out.state();
        assertThat(state.path("lines")).hasSize(2);
        assertThat(state.path("lines").get(1).path("content").asString()).isEqualTo("第二句。");

        out = engine.reduce(state, "player", audio("audioDone", OP, 1));
        state = out.state();
        ObjectNode done = cmd("operationCompleted");
        done.put("operationId", OP);
        done.put("outcome", "completed");
        out = engine.reduce(state, "agent", done);
        state = out.state();
        assertThat(state.path("turn").path("phase").asString()).isEqualTo("presenting");

        ObjectNode settled = cmd("operationSettled");
        settled.put("operationId", OP);
        settled.put("outcome", "completed");
        out = engine.reduce(state, "agent", settled);
        assertThat(out.state().path("turn").path("phase").asString()).isEqualTo("idle");
        assertThat(out.state().path("turn").path("operationId").isNull()).isTrue();
    }

    @Test
    @DisplayName("text 模式：语音块也要等 audioStarted 才揭示，不再整段冒出")
    void textModeStillWaitsForAudioStarted() {
        ObjectNode state = engine.initialState();
        ObjectNode mode = cmd("setPresentationMode");
        mode.put("presentationMode", "text");
        state = engine.reduce(state, "player", mode).state();

        CartridgeEngine.ApplyResult out = engine.reduce(state, "agent", ingestBlock(OP, MSG, 0, "先别显示。", true));
        assertThat(out.state().path("lines")).isEmpty();
        assertThat(out.state().path("presentationMode").asString()).isEqualTo("text");

        // 前端 audioStarted 到了才揭示；audioDone 才推进 presented
        out = engine.reduce(out.state(), "player", audio("audioStarted", OP, 0));
        assertThat(out.state().path("lines")).hasSize(1);
        assertThat(out.state().path("operations").path(OP).path("presentedThrough").asInt()).isEqualTo(-1);
        out = engine.reduce(out.state(), "player", audio("audioDone", OP, 0));
        assertThat(out.state().path("operations").path(OP).path("presentedThrough").asInt()).isEqualTo(0);
    }

    @Test
    @DisplayName("audioStarted 乱序会等待前面的块；切 text 模式会补揭示")
    void outOfOrderAndSwitchToText() {
        ObjectNode state = engine.initialState();
        state = engine.reduce(state, "agent", ingestBlock(OP, MSG, 0, "零。", true)).state();
        state = engine.reduce(state, "agent", ingestBlock(OP, MSG, 1, "一。", true)).state();

        // block 1 先开始：0 还没开始，所以一也不该揭示
        state = engine.reduce(state, "player", audio("audioStarted", OP, 1)).state();
        assertThat(state.path("lines")).isEmpty();
        // 游标按连续推进：1 先到但 0 没开始，所以 startedThrough 仍是 -1（等 0 补齐）
        assertThat(state.path("operations").path(OP).path("startedThrough").asInt()).isEqualTo(-1);

        // 切 text：挂起的 0、1 一起揭示
        ObjectNode mode = cmd("setPresentationMode");
        mode.put("presentationMode", "text");
        CartridgeEngine.ApplyResult out = engine.reduce(state, "player", mode);
        assertThat(out.state().path("lines")).hasSize(2);
    }

    @Test
    @DisplayName("applyCut 之后超出的块不再揭示")
    void applyCut() {
        ObjectNode state = engine.initialState();
        state = engine.reduce(state, "agent", ingestBlock(OP, MSG, 0, "零。", true)).state();
        state = engine.reduce(state, "agent", ingestBlock(OP, MSG, 1, "一。", true)).state();
        ObjectNode cut = cmd("applyCut");
        cut.put("operationId", OP);
        cut.put("proposedCut", 0);
        CartridgeEngine.ApplyResult out = engine.reduce(state, "player", cut);
        assertThat(out.result().path("cutBlockId").asInt()).isEqualTo(0);

        // 提示词里的 1 > cut(0)：即使 audioStarted(1) 也不揭示
        out = engine.reduce(out.state(), "player", audio("audioStarted", OP, 1));
        assertThat(out.state().path("lines")).isEmpty();
    }

    @Test
    @DisplayName("空文本、错误角色、非法情绪、未知指令都会被拒")
    void invalidCommands() {
        ObjectNode state = engine.initialState();
        ObjectNode empty = cmd("playerMessage");
        empty.put("text", "   ");
        assertThatThrownBy(() -> engine.reduce(state, "player", empty))
                .isInstanceOf(CartridgeEngine.CommandRejected.class);

        ObjectNode cmd = cmd("playerMessage");
        cmd.put("text", "你好");
        assertThatThrownBy(() -> engine.reduce(state, "agent", cmd))
                .isInstanceOf(CartridgeEngine.CommandRejected.class);

        ObjectNode badEmotion = ingestBlock(OP, MSG, 0, "嗯。", true);
        badEmotion.put("emotion", "温柔");
        assertThatThrownBy(() -> engine.reduce(state, "agent", badEmotion))
                .isInstanceOf(CartridgeEngine.CommandRejected.class);

        ObjectNode unknown = cmd("shrug");
        assertThatThrownBy(() -> engine.reduce(state, "player", unknown))
                .isInstanceOf(CartridgeEngine.CommandRejected.class);
    }

    @Test
    @DisplayName("setPresentationMode 只接受 audio|text")
    void presentationMode() {
        ObjectNode state = engine.initialState();
        ObjectNode cmd = cmd("setPresentationMode");
        cmd.put("presentationMode", "text");
        CartridgeEngine.ApplyResult out = engine.reduce(state, "player", cmd);
        assertThat(out.state().path("presentationMode").asString()).isEqualTo("text");

        ObjectNode bad = cmd("setPresentationMode");
        bad.put("presentationMode", "video");
        assertThatThrownBy(() -> engine.reduce(state, "player", bad))
                .isInstanceOf(CartridgeEngine.CommandRejected.class);
    }
}
