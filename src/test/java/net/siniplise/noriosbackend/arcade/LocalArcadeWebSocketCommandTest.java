package net.siniplise.noriosbackend.arcade;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Signal 账号恢复与登录命令（{@code manifold.command.request}）的回归钉子。
 *
 * <p>行为按 MF-Dust 发行包的既有实现对齐：
 * <ul>
 *   <li>恢复码来自 `文稿/账户恢复码.txt` 的 `--- 消息 ---` 段（`XXXX-XXXX-XXXX-XXXX`）；</li>
 *   <li>临时密码来自世界包 `variables.signalTempPassword`（`sig-xxxx-xxxx`），
 *       <b>不是本地随机生成</b> —— 本地产的密码登录时必然对不上；</li>
 *   <li>登录用世界包账号（非空即可）+ 这个临时密码。</li>
 * </ul>
 */
class LocalArcadeWebSocketCommandTest {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private static final String RECOVERY_BODY = """
            --- 邮箱 ---
            me@manifold.institute

            9XQ2 4FBM 7KTD 1RWE
            6ZPL 3CGH 8VAN 5JKU

            --- 消息 ---
            +1 (555) 080-4215

            7K4P-2WQ9-6ZTM-1XAH
            B3RV-8NCD-4LFE-9GUS

            --- GetHub ---
            manifold-research
            """;

    @Test
    @DisplayName("恢复码正确：下发世界包里的临时密码，且用它登录成功")
    void recoverThenLogin(@TempDir Path dir) throws Exception {
        LocalArcadeWebSocket ws = wsWithPack(dir);

        JsonNode recovered = command(ws, "signal.recover",
                Map.of("recoveryCode", "7k4p-2wq9-6ztm-1xah"));
        assertThat(recovered.path("ok").asBoolean()).isTrue();
        // 临时密码必须与世界包一致（sig-xxxx-xxxx），不能是本地随机串
        assertThat(recovered.path("result").path("tempPassword").asString()).isEqualTo("sig-1HZO-15B");

        JsonNode loggedIn = command(ws, "signal.login",
                Map.of("username", "me@manifold.institute", "password", "SIG-1hZO-15b"));
        assertThat(loggedIn.path("ok").asBoolean()).isTrue();
        assertThat(loggedIn.path("result").path("ok").asBoolean()).isTrue();
    }

    @Test
    @DisplayName("消息段的码都有效；邮箱段的码不算")
    void onlySignalSectionCodesAreAccepted(@TempDir Path dir) throws Exception {
        LocalArcadeWebSocket ws = wsWithPack(dir);

        assertThat(command(ws, "signal.recover",
                Map.of("recoveryCode", "B3RV-8NCD-4LFE-9GUS")).path("ok").asBoolean()).isTrue();

        JsonNode mailCode = command(ws, "signal.recover",
                Map.of("recoveryCode", "9XQ2 4FBM 7KTD 1RWE"));
        assertThat(mailCode.path("ok").asBoolean()).isFalse();
        assertThat(mailCode.path("error").asString()).isEqualTo("invalid recovery code");
    }

    @Test
    @DisplayName("恢复码错误：回 ok:false，不假装成功")
    void unknownRecoveryCodeIsRejected(@TempDir Path dir) throws Exception {
        LocalArcadeWebSocket ws = wsWithPack(dir);

        JsonNode rejected = command(ws, "signal.recover",
                Map.of("recoveryCode", "AAAA-BBBB-CCCC-DDDD"));
        assertThat(rejected.path("ok").asBoolean()).isFalse();
        assertThat(rejected.path("error").asString()).isEqualTo("invalid recovery code");
    }

    @Test
    @DisplayName("登录密码错误：回 ok:false")
    void wrongPasswordIsRejected(@TempDir Path dir) throws Exception {
        LocalArcadeWebSocket ws = wsWithPack(dir);
        command(ws, "signal.recover", Map.of("recoveryCode", "7K4P-2WQ9-6ZTM-1XAH"));

        JsonNode rejected = command(ws, "signal.login",
                Map.of("username", "me@manifold.institute", "password", "sig-WRONG"));
        assertThat(rejected.path("ok").asBoolean()).isFalse();
    }

    private static LocalArcadeWebSocket wsWithPack(Path dir) throws Exception {
        LocalArcadeWebSocket ws = new LocalArcadeWebSocket();
        ws.attachArtifacts(new net.siniplise.noriosbackend.content.WorldPack(writePack(dir)));
        return ws;
    }

    private static Path writePack(Path dir) throws Exception {
        ObjectNode pack = MAPPER.createObjectNode();
        pack.putObject("variables").put("signalTempPassword", "sig-1HZO-15B");
        ObjectNode file = MAPPER.createObjectNode();
        file.put("id", "file.recovery_keys");
        file.put("type", "file");
        file.putObject("data")
                .put("display_path", "文稿/账户恢复码.txt")
                .put("mime", "text/plain")
                .put("body_md", RECOVERY_BODY);
        pack.putArray("file_artifacts").add(file);
        Path path = dir.resolve("recovery_pack.json");
        Files.writeString(path, MAPPER.writeValueAsString(pack));
        return path;
    }

    /** 发一条 `manifold.command.request` 事件帧，回包 payload 原样返回。 */
    private static JsonNode command(LocalArcadeWebSocket ws, String command, Map<String, String> fields) {
        ObjectNode payload = MAPPER.createObjectNode();
        payload.put("command", command);
        ObjectNode inner = payload.putObject("payload");
        fields.forEach(inner::put);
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

    @Test
    @DisplayName("邮件初始只给静态三封；第一封安全通告等 mail.advisory.unlocked，其余等 <id>.unlocked")
    void mailOnlyStaticVisibleByDefault(@TempDir Path dir) throws Exception {
        LocalArcadeWebSocket ws = wsWithMailPack(dir);

        assertThat(artifactIds(ws, "mail"))
                .containsExactlyInAnyOrder("mail.researcher_decline",
                        "mail.acq_strategic", "mail.journalist_apology");

        // Q82：第一封《【安全通告】…》不再开局静默可见，要等 StoryBeats 发的 unlocked
        ws.resetFacts(java.util.Set.of("mail.advisory.unlocked", "mail.help.unlocked"));
        assertThat(artifactIds(ws, "mail"))
                .containsExactlyInAnyOrder("mail.advisory", "mail.researcher_decline",
                        "mail.acq_strategic", "mail.journalist_apology", "mail.help");
    }

    @Test
    @DisplayName("账户恢复码文件要 bookcipher.solved 才出现（文稿目录也不例外）")
    void recoveryKeysHiddenUntilBookcipher(@TempDir Path dir) throws Exception {
        LocalArcadeWebSocket ws = wsWithPack(dir);

        assertThat(artifactIds(ws, "file")).isEmpty();

        ws.resetFacts(java.util.Set.of("bookcipher.solved"));
        assertThat(artifactIds(ws, "file")).containsExactly("file.recovery_keys");
    }

    private static LocalArcadeWebSocket wsWithMailPack(Path dir) throws Exception {
        LocalArcadeWebSocket ws = new LocalArcadeWebSocket();
        ws.attachArtifacts(new net.siniplise.noriosbackend.content.WorldPack(writeMailPack(dir)));
        return ws;
    }

    private static Path writeMailPack(Path dir) throws Exception {
        ObjectNode pack = MAPPER.createObjectNode();
        String[][] mails = {
                {"mail.advisory", "安全通告", "security-advisory@futurum.tech"},
                {"mail.acq_strategic", "终端接管通知", "strategic@futurum.tech"},
                {"mail.researcher_decline", "我的回复", "me@manifold.institute"},
                {"mail.journalist_apology", "关于您专访稿件的说明", "lin@meridianpost.com"},
                {"mail.help", "请帮帮我", "unknown@???"},
        };
        var arr = pack.putArray("mail_artifacts");
        for (String[] m : mails) {
            ObjectNode a = arr.addObject();
            a.put("id", m[0]);
            a.put("type", "mail");
            a.put("surfacedAt", 0L);
            a.putObject("data").put("subject", m[1]).put("from", m[2]).put("body_md", "正文");
        }
        Path path = dir.resolve("mail_pack.json");
        Files.writeString(path, MAPPER.writeValueAsString(pack));
        return path;
    }

    /** 发一条 `manifold.artifacts.request` 事件帧，返回 artifacts 的 id 列表。 */
    private static List<String> artifactIds(LocalArcadeWebSocket ws, String type) {
        ObjectNode payload = MAPPER.createObjectNode();
        payload.put("artifactType", type);
        ObjectNode frame = MAPPER.createObjectNode();
        frame.put("type", "event");
        frame.put("channel", "manifold.artifacts.request");
        frame.put("cartridgeId", "manifold.web");
        frame.put("requestId", "art-1");
        frame.set("payload", payload);
        List<String> out = new ArrayList<>();
        ws.handleEvent(frame, out::add);
        assertThat(out).hasSize(1);
        JsonNode artifacts = MAPPER.readTree(out.get(0)).path("payload").path("artifacts");
        List<String> ids = new ArrayList<>();
        artifacts.forEach(a -> ids.add(a.path("id").asString()));
        return ids;
    }
}
