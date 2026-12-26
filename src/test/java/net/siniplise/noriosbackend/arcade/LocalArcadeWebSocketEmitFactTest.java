package net.siniplise.noriosbackend.arcade;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import net.siniplise.noriosbackend.app.SessionRuntime;
import net.siniplise.noriosbackend.arcade.cartridge.CartridgeRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * 【G18】{@code client.emitFact} 走的是 {@code manifold.command.request}（event 帧），
 * 不经 {@code observeUpstreamFrame}。只回 {@code {ok:true,result:{queued:true}}} 不记账的话，
 * 下载按钮发了 {@code futurum.doc2.downloaded} 也永远进不了会话事实 —— 论文就不会出现在「下载」目录。
 *
 * <p>这条测试钉死：ack 之外，这个 fact 必须真的进了会话事实（{@code SessionRuntime.snapshot().facts()}）。
 */
class LocalArcadeWebSocketEmitFactTest {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    @Test
    @DisplayName("G18：client.emitFact 除了回 queued，还要把 fact 记进会话事实")
    void emitFactIsRecordedInSessionFacts() throws Exception {
        SessionRuntime runtime = new SessionRuntime("test");
        try {
            LocalArcadeWebSocket ws = new LocalArcadeWebSocket(new CartridgeRegistry(), runtime);

            JsonNode reply = emitFact(ws, "futurum.doc2.downloaded");

            assertThat(reply.path("ok").asBoolean()).as("回包仍然要 ok:true").isTrue();
            assertThat(reply.path("result").path("queued").asBoolean()).isTrue();
            var snap = runtime.snapshot().get(5, TimeUnit.SECONDS);
            assertThat(snap.facts())
                    .as("fact 必须真的进了会话事实，否则「下载」目录看不到刚下载的文件")
                    .contains("futurum.doc2.downloaded");
        } finally {
            runtime.close();
        }
    }

    /** 发一条 {@code manifold.command.request} 的 {@code client.emitFact} 事件帧，返回回包 payload。 */
    private static JsonNode emitFact(LocalArcadeWebSocket ws, String factId) throws Exception {
        ObjectNode payload = MAPPER.createObjectNode();
        payload.put("command", "client.emitFact");
        payload.putObject("payload").put("factId", factId);
        ObjectNode frame = MAPPER.createObjectNode();
        frame.put("type", "event");
        frame.put("channel", "manifold.command.request");
        frame.put("cartridgeId", "manifold.web");
        frame.put("requestId", "r-1");
        frame.set("payload", payload);

        List<String> out = new ArrayList<>();
        ws.handleEvent(frame, out::add);
        assertThat(out).hasSize(1);
        return MAPPER.readTree(out.get(0)).path("payload");
    }
}
