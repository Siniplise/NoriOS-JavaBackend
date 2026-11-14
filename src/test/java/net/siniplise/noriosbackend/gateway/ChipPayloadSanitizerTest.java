package net.siniplise.noriosbackend.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 芯片报文清洗的钉子。
 *
 * <h2>为什么值得单独一套测试</h2>
 * 这是全仓**唯一**会改写下行文本帧的地方。写错的两个方向后果都很重：
 * <ul>
 *   <li>洗得太多 / 洗错了通道 ⇒ 局面报文被改，卡带行为变成"偶尔不动"这种极难归因的 bug；</li>
 *   <li>洗得不够 ⇒ 客户端 `.strict()` 抛错，请求 Promise 永不 resolve，界面卡在「解压中」。</li>
 * </ul>
 * 所以两头都要钉：该洗的一定洗掉，不该碰的一个字节都不许动。
 */
class ChipPayloadSanitizerTest {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    @Test
    @DisplayName("★ status.result 多带 scanCount ⇒ 剥掉，其余字段保留")
    void stripsScanCount() {
        // 这一段就是 2026-11-15 用户控制台里那条报错的原文形状
        String raw = "{\"type\":\"event\",\"channel\":\"manifold.chip.status.result\",\"payload\":"
                + "{\"capacity\":5,\"heat\":2,\"coolEveryMs\":300000,\"nextCoolAtMs\":1794679999999,"
                + "\"serverNowMs\":1794679800000,\"scanCount\":7}}";
        String out = ChipPayloadSanitizer.sanitize(raw);

        assertThat(out).as("必须改写").isNotNull();
        JsonNode p = MAPPER.readTree(out).get("payload");
        assertThat(p.has("scanCount")).as("scanCount 是客户端不认的键，必须没有").isFalse();
        assertThat(p.get("capacity").asInt()).isEqualTo(5);
        assertThat(p.get("heat").asInt()).isEqualTo(2);
        assertThat(p.get("coolEveryMs").asInt()).isEqualTo(300000);
        assertThat(p.get("nextCoolAtMs").asLong()).isEqualTo(1794679999999L);
        assertThat(p.get("serverNowMs").asLong()).isEqualTo(1794679800000L);
    }

    @Test
    @DisplayName("status：缺必填字段 ⇒ 补默认值（capacity>0 / coolEveryMs>0 / serverNowMs>0）")
    void fillsRequired() {
        String raw = "{\"type\":\"event\",\"channel\":\"manifold.chip.status\","
                + "\"payload\":{\"extra\":1}}";
        JsonNode p = MAPPER.readTree(ChipPayloadSanitizer.sanitize(raw)).get("payload");

        assertThat(p.has("extra")).isFalse();
        assertThat(p.get("capacity").asInt()).isGreaterThan(0);
        assertThat(p.get("heat").asInt()).isGreaterThanOrEqualTo(0);
        assertThat(p.get("coolEveryMs").asInt()).isGreaterThan(0);
        assertThat(p.get("serverNowMs").asLong()).isGreaterThan(0);
        assertThat(p.has("nextCoolAtMs")).as("可选字段缺失时不该凭空造一个").isFalse();
    }

    @Test
    @DisplayName("scan.result：kind 只允许 readout/unsupported/fried，其余键全删")
    void normalizesScanResult() {
        String raw = "{\"type\":\"event\",\"channel\":\"manifold.chip.scan.result\","
                + "\"payload\":{\"kind\":\"weird\",\"text\":\"扫描完成\",\"scanCount\":3,\"noise\":true}}";
        JsonNode p = MAPPER.readTree(ChipPayloadSanitizer.sanitize(raw)).get("payload");

        assertThat(p.get("kind").asString()).isEqualTo("readout");
        assertThat(p.get("text").asString()).isEqualTo("扫描完成");
        assertThat(p.has("scanCount")).isFalse();
        assertThat(p.has("noise")).isFalse();
    }

    @Test
    @DisplayName("★ 局面/帧流报文一律不许动（铁律：文本帧原样透传）")
    void leavesEverythingElseAlone() {
        String[] untouched = {
            // 卡带局面：里面本来就有很多字段，一个都不许删
            "{\"type\":\"runtime_transition\",\"version\":30,\"cartridgeId\":\"cakeduel\","
                    + "\"transition\":{\"patches\":[{\"op\":\"replace\",\"path\":\"/game\",\"value\":{}}]}}",
            // 非 chip 通道的 event
            "{\"type\":\"event\",\"channel\":\"manifold.artifacts.invalidated\","
                    + "\"payload\":{\"reason\":\"x\",\"whatever\":1}}",
            // chip 前缀但通道不在白名单里
            "{\"type\":\"event\",\"channel\":\"manifold.chip.other\",\"payload\":{\"scanCount\":1}}",
            // 不带 channel
            "{\"type\":\"event\",\"payload\":{\"scanCount\":1}}",
            // 不是 event
            "{\"type\":\"dispatch_ack\",\"headVersion\":31,\"scanCount\":1}",
        };
        for (String raw : untouched) {
            assertThat(ChipPayloadSanitizer.sanitize(raw))
                    .as("不该改写：%s", raw)
                    .isNull();
        }
    }

    @Test
    @DisplayName("★ 脏数据不许抛：解析失败返回 null（调用方原样转发）")
    void neverThrows() {
        assertThat(ChipPayloadSanitizer.sanitize(null)).isNull();
        assertThat(ChipPayloadSanitizer.sanitize("")).isNull();
        assertThat(ChipPayloadSanitizer.sanitize("not json at all, but has manifold.chip. inside it"))
                .as("含关键词但不是 JSON ⇒ 解析失败 ⇒ 原样放行，不抛也不丢帧")
                .isNull();
        assertThat(ChipPayloadSanitizer.sanitize("{\"type\":\"event\",\"channel\":\"manifold.chip.status\","
                + "\"payload\":\"这是字符串不是对象\"}"))
                .as("payload 不是对象 ⇒ 不动")
                .isNull();
    }

    @Test
    @DisplayName("本来就是合法形状 ⇒ 不产生无谓改写（不做无意义的 stringify）")
    void noChangeNoRewrite() {
        String raw = "{\"type\":\"event\",\"channel\":\"manifold.chip.status.result\",\"payload\":"
                + "{\"capacity\":5,\"heat\":0,\"coolEveryMs\":300000,\"serverNowMs\":1794679800000}}";
        assertThat(ChipPayloadSanitizer.sanitize(raw))
                .as("没有多余字段就不该重写——重写会改变字段顺序，能少动就少动")
                .isNull();
    }
}
