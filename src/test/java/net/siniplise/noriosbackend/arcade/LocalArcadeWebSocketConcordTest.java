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
 * 【Q95】concord 后台登录页（{@code https://concord-clinic.med/login}）的表单调
 * {@code window.arcade.invoke('concord.login.submit', {password})}。
 *
 * <p>钉死：对密码要写 {@code jack.backend_access} 并回 {@code {ok:true, redirect:"/admin"}}；
 * 错密码不回 ok，也不写 fact。缺分支时它会落到「未实现的本地命令」，页面永远提示密码不正确。
 */
class LocalArcadeWebSocketConcordTest {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    @Test
    @DisplayName("Q95：concord 正确密码 → result.ok=true 且 redirect=/admin，并记 jack.backend_access")
    void correctPasswordRecordsFactAndRedirects() throws Exception {
        SessionRuntime runtime = new SessionRuntime("test");
        try {
            LocalArcadeWebSocket ws = new LocalArcadeWebSocket(new CartridgeRegistry(), runtime);

            JsonNode reply = login(ws, "xiaoyu1123");

            assertThat(reply.path("ok").asBoolean()).as("外层 ok").isTrue();
            assertThat(reply.path("result").path("ok").asBoolean()).as("页面读 result.ok").isTrue();
            assertThat(reply.path("result").path("redirect").asString()).isEqualTo("/admin");
            var snap = runtime.snapshot().get(5, TimeUnit.SECONDS);
            assertThat(snap.facts())
                    .as("登录成功要写 jack.backend_access（登录页订阅它并跳 /admin）")
                    .contains("jack.backend_access");
        } finally {
            runtime.close();
        }
    }

    @Test
    @DisplayName("Q95：concord 错密码 → result.ok=false，且不记 fact")
    void wrongPasswordDoesNotRecordFact() throws Exception {
        SessionRuntime runtime = new SessionRuntime("test");
        try {
            LocalArcadeWebSocket ws = new LocalArcadeWebSocket(new CartridgeRegistry(), runtime);

            JsonNode reply = login(ws, "wrong-password");

            assertThat(reply.path("ok").asBoolean()).as("通信本身成功").isTrue();
            assertThat(reply.path("result").path("ok").asBoolean()).as("业务失败由页面读 result.ok").isFalse();
            var snap = runtime.snapshot().get(5, TimeUnit.SECONDS);
            assertThat(snap.facts()).doesNotContain("jack.backend_access");
        } finally {
            runtime.close();
        }
    }

    @Test
    @DisplayName("Q95：concord 缺 password 字段 → 不当成功")
    void missingPasswordIsRejected() throws Exception {
        SessionRuntime runtime = new SessionRuntime("test");
        try {
            LocalArcadeWebSocket ws = new LocalArcadeWebSocket(new CartridgeRegistry(), runtime);
            ObjectNode payload = MAPPER.createObjectNode();
            payload.put("command", "concord.login.submit");
            payload.putObject("payload");

            JsonNode reply = send(ws, payload);

            assertThat(reply.path("result").path("ok").asBoolean()).isFalse();
        } finally {
            runtime.close();
        }
    }

    /** 发一条 {@code manifold.command.request} 的 concord 登录事件帧，返回回包 payload。 */
    private static JsonNode login(LocalArcadeWebSocket ws, String password) throws Exception {
        ObjectNode payload = MAPPER.createObjectNode();
        payload.put("command", "concord.login.submit");
        payload.putObject("payload").put("password", password);
        return send(ws, payload);
    }

    private static JsonNode send(LocalArcadeWebSocket ws, ObjectNode payload) throws Exception {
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
