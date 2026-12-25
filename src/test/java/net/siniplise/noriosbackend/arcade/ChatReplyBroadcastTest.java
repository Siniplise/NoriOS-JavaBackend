package net.siniplise.noriosbackend.arcade;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * 聊天卡带回复的广播形状：{@code runtime_transition} 的 {@code cartridgeId} 必须是
 * {@code chat}（前端按 cartridgeId 匹配 runtime），不能误传成 worldId ——
 * 传错时整帧被前端丢弃，表现是「LLM 答了但对话里不显示」。
 *
 * <p>同时盯住分段流式：她的回复先 ingestBlock 挂起，等 audioStarted 才逐个
 * 揭示；没媒体连接时服务端自己补 audioStarted / audioDone，文字仍按块出现。
 */
class ChatReplyBroadcastTest {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    @Test
    @DisplayName("她的回复流式广播：cartridgeId=chat，事件带 agent_message 且等 audioStarted 才揭示")
    void agentReplyBroadcastsChatCartridgeId() {
        LocalArcadeWebSocket ws = new LocalArcadeWebSocket();
        List<String> broadcasts = new CopyOnWriteArrayList<>();
        ws.outboxes.add(broadcasts::add);
        ws.setChatReply(text -> new LocalArcadeWebSocket.ChatReply("我在，你说。", "happy"));
        List<String> replies = new ArrayList<>();

        ObjectNode frame = MAPPER.createObjectNode();
        frame.put("type", "dispatch");
        frame.put("actor", "player");
        frame.put("cartridgeId", "chat");
        frame.put("requestId", "chat-1");
        ObjectNode cmd = frame.putObject("cmd");
        cmd.put("type", "playerMessage");
        cmd.put("text", "你在吗");
        ws.handleDispatch(frame, replies::add);

        List<JsonNode> frames = broadcasts.stream().map(ChatReplyBroadcastTest::json).toList();
        List<JsonNode> transitions = frames.stream()
                .filter(f -> "runtime_transition".equals(f.path("type").asString()))
                .toList();
        // 玩家一条 + 她这一轮的操作开始/入块/完成/揭示/收束
        assertThat(transitions.size()).isGreaterThanOrEqualTo(7);
        for (JsonNode transition : transitions) {
            assertThat(transition.path("cartridgeId").asString()).isEqualTo("chat");
        }
        JsonNode agent = transitions.stream()
                .filter(t -> t.path("transition").path("events").path(0).path("type").asString()
                        .equals("agent_message"))
                .findFirst()
                .orElseThrow();
        JsonNode event = agent.path("transition").path("events").path(0);
        assertThat(event.path("content").asString()).isEqualTo("我在，你说。");
        assertThat(event.path("blockId").asInt()).isZero();
        assertThat(event.path("isSpeech").asBoolean()).isTrue();
        assertThat(event.path("blockType").asString()).isEqualTo("text");
        assertThat(event.path("emotion").asString()).isEqualTo("happy");

        // 揭示发生在 audioStarted 之后：audioStarted 那一帧之前没有 agent_message
        int audioStartedAt = -1;
        for (int i = 0; i < transitions.size(); i++) {
            JsonNode t = transitions.get(i).path("transition");
            if ("audioStarted".equals(t.path("cmd").path("type").asString())) {
                audioStartedAt = i;
                break;
            }
        }
        assertThat(audioStartedAt).isGreaterThan(0);
        for (int i = 0; i < audioStartedAt; i++) {
            assertThat(transitions.get(i).path("transition").path("events").path(0).path("type")
                    .asString()).isNotEqualTo("agent_message");
        }

        assertThat(agent.path("worldId").asString()).isEqualTo(ws.worldId());
        assertThat(agent.path("cartridgeId").asString()).isNotEqualTo(agent.path("worldId").asString());

        assertThat(frames.stream()
                .filter(f -> "visibility_fence_advanced".equals(f.path("type").asString()))
                .allMatch(f -> "chat".equals(f.path("cartridgeId").asString()))).isTrue();
    }

    @Test
    @DisplayName("splitReplyBlocks：按段/句切块，碎句并邻句，超过 6 块并尾块")
    void splitsReplyIntoReadableBlocks() {
        List<String> blocks = LocalArcadeWebSocket.splitReplyBlocks("第一句话说完了。第二句也来了！\n\n第三段很短。");
        assertThat(blocks).hasSize(3);
        assertThat(blocks.get(0)).isEqualTo("第一句话说完了。");
        assertThat(blocks.get(1)).isEqualTo("第二句也来了！");
        assertThat(blocks.get(2)).isEqualTo("第三段很短。");

        String many = "这是第一句比较长的内容。".repeat(10);
        List<String> capped = LocalArcadeWebSocket.splitReplyBlocks(many);
        assertThat(capped).hasSize(6);
        assertThat(String.join("", capped)).isEqualTo(many);
    }

    private static JsonNode json(String text) {
        return MAPPER.readTree(text);
    }
}
