package net.siniplise.noriosbackend.arcade.cartridge;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

import java.nio.file.Files;
import java.nio.file.Path;
import net.siniplise.noriosbackend.arcade.CartridgeRuntime;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * 蛋糕对决引擎对上游 **Python→Rust parity 夹具**的回放。
 *
 * <p>夹具位置（本机参考仓库，可缺）：
 * {@code NoriLocalMaster/rust/crates/nori-core/tests/fixtures/reducer_transcripts/cakeduel.json}。
 * 它记录的是退役 Python 后端每一步的期望：ok/error、committed、result、events、完整 state，
 * 并额外钉住 head/visible 版本推进。Rust 参考实现已通过它；我们照它验 Java 实现。
 *
 * <h2>为什么洗牌区要当通配</h2>
 * 夹具 README 原文：cakeduel 的 shuffled engine zones 在固定 seed 下也**被 mask 成
 * {@code "<random>"}**，因为"Rust's RNG stream is not Python's"。我们同理：
 * 只比规则输出，不比牌序。牌序差不是 bug，规则差才是。
 *
 * <p>夹具不存在时整类 skip（不把机器相关路径变成 CI 的硬依赖）。
 */
class CakeduelFixtureReplayTest {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private static final Path FIXTURE = Path.of(
            System.getProperty("user.home"),
            "WorkBuddy/NoriLocalMaster/rust/crates/nori-core/"
                    + "tests/fixtures/reducer_transcripts/cakeduel.json");

    private static final long FIXED_CLOCK_MS = 1_700_000_000_000L;

    @Test
    @DisplayName("逐步回放：ok/error/committed/result/events/state 全部对上，版本单调 +1")
    void replayPythonParityFixture() throws Exception {
        Assumptions.assumeTrue(Files.exists(FIXTURE), "本机没有参考夹具，跳过");
        JsonNode fixture = MAPPER.readTree(Files.readAllBytes(FIXTURE));
        assertThat(fixture.path("cartridge").asString()).isEqualTo("cakeduel");

        CakeduelEngine engine = new CakeduelEngine(() -> FIXED_CLOCK_MS);
        CartridgeRuntime runtime = CartridgeRuntime.of(engine);
        long expectedVersion = 0;
        int stepIndex = 0;
        for (JsonNode step : fixture.path("steps")) {
            stepIndex++;
            String actor = step.path("actor").asString();
            JsonNode cmd = step.path("cmd");
            boolean expectedOk = step.path("ok").asBoolean();

            ObjectNode actual = MAPPER.createObjectNode();
            boolean committed = false;
            if (expectedOk) {
                CartridgeRuntime.Commit commit = runtime.dispatch(actor, cmd);
                committed = commit.committed();
                actual.put("ok", true);
                actual.putNull("error");
                actual.put("committed", committed);
                if (commit.result() == null) {
                    actual.putNull("result");
                } else {
                    actual.set("result", commit.result());
                }
                ArrayNode events = MAPPER.createArrayNode();
                if (commit.committed()) {
                    for (JsonNode event : commit.transition().path("events")) {
                        events.add(event);
                    }
                }
                actual.set("events", events);
            } else {
                try {
                    runtime.dispatch(actor, cmd);
                    fail("step " + stepIndex + " 期望被拒绝，但提交了：" + cmd);
                } catch (CartridgeEngine.CommandRejected rejected) {
                    committed = false;
                    actual.put("ok", false);
                    actual.put("error", rejected.getMessage());
                    actual.put("committed", false);
                    actual.putNull("result");
                    actual.set("events", MAPPER.createArrayNode());
                }
            }
            actual.set("state", runtime.state());

            String label = "step " + stepIndex + " " + actor + " " + cmd.path("type").asString();
            assertMatches(step.path("ok"), actual.path("ok"), label + "/ok");
            assertMatches(step.path("error"), actual.path("error"), label + "/error");
            assertMatches(step.path("committed"), actual.path("committed"), label + "/committed");
            assertMatches(step.path("result"), actual.path("result"), label + "/result");
            assertMatches(step.path("events"), actual.path("events"), label + "/events");
            assertMatches(step.path("state"), actual.path("state"), label + "/state");

            expectedVersion += step.path("committed").asBoolean() ? 1 : 0;
            assertThat(runtime.headVersion()).as(label + " headVersion").isEqualTo(expectedVersion);
            assertThat(runtime.visibleVersion()).as(label + " visibleVersion").isEqualTo(expectedVersion);
        }
        assertThat(stepIndex).isGreaterThan(0);
    }

    // ── mask-aware 比较 ─────────────────────────────────────

    private static void assertMatches(JsonNode expected, JsonNode actual, String path) {
        if (expected != null && expected.isString() && "<random>".equals(expected.asString())) {
            assertThat(actual).as("%s：被 mask 的随机区应是数组", path).isNotNull();
            assertThat(actual.isArray()).as("%s：被 mask 的随机区应是数组", path).isTrue();
            return;
        }
        if (expected == null || expected.isNull()) {
            assertThat(actual).as(path).isNotNull();
            assertThat(actual.isNull()).as(path).isTrue();
            return;
        }
        assertThat(actual).as(path).isNotNull();
        if (expected.isObject()) {
            assertThat(actual.isObject()).as(path).isTrue();
            assertThat(actual.size()).as("%s 的字段集合", path).isEqualTo(expected.size());
            for (String key : expected.propertyNames()) {
                assertMatches(expected.get(key), actual.get(key), path + "/" + key);
            }
        } else if (expected.isArray()) {
            assertThat(actual.isArray()).as(path).isTrue();
            assertThat(actual.size()).as(path + " 长度").isEqualTo(expected.size());
            for (int i = 0; i < expected.size(); i++) {
                assertMatches(expected.get(i), actual.get(i), path + "/" + i);
            }
        } else if (expected.isNumber()) {
            assertThat(actual.isNumber()).as(path).isTrue();
            assertThat(actual.decimalValue()).as(path).isEqualByComparingTo(expected.decimalValue());
        } else if (expected.isBoolean()) {
            assertThat(actual.isBoolean()).as(path).isTrue();
            assertThat(actual.asBoolean()).as(path).isEqualTo(expected.asBoolean());
        } else if (expected.isString()) {
            assertThat(actual.isString()).as(path).isTrue();
            assertThat(actual.asString()).as(path).isEqualTo(expected.asString());
        }
    }
}
