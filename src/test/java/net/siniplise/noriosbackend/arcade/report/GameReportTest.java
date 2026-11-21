package net.siniplise.noriosbackend.arcade.report;

import static org.assertj.core.api.Assertions.assertThat;

import net.siniplise.noriosbackend.arcade.cartridge.CartridgeEngine.ApplyResult;
import net.siniplise.noriosbackend.arcade.report.GameReport.Kind;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 战报必须是**结构**，不是句子。
 *
 * <p>这里的断言刻意不去正则匹配 {@code toPromptText()}：
 * 如果哪天有人把"谁赢了"改成从文本里读，这些测试会先炸。
 */
class GameReportTest {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private static ApplyResult result(String... eventsJson) {
        var state = MAPPER.createObjectNode();
        var res = MAPPER.createObjectNode();
        var arr = MAPPER.createArrayNode();
        for (String j : eventsJson) {
            arr.add(MAPPER.readTree(j));
        }
        return new ApplyResult(state, res, arr);
    }

    @Test
    @DisplayName("森林寻宝：clue / guess / game_over 都变成带 by 的结构化条目")
    void codenames() {
        GameReport report = GameReportFactory.build("codenames", null, 7, result(
                "{\"type\":\"game_start\"}",
                "{\"type\":\"clue\",\"by\":\"player\",\"word\":\"森林\",\"count\":2}",
                "{\"type\":\"guess\",\"by\":\"agent\",\"word\":\"树木\",\"result\":\"agent\"}",
                "{\"type\":\"guess\",\"by\":\"player\",\"word\":\"石头\",\"result\":\"bystander\"}",
                "{\"type\":\"game_over\",\"winner\":\"bystander\"}")
                .events());

        assertThat(report.gameName()).isEqualTo("森林寻宝");
        assertThat(report.lines()).extracting(GameReport.Line::kind)
                .containsExactly(Kind.START, Kind.CLUE, Kind.GUESS, Kind.GUESS, Kind.RESULT);
        assertThat(report.lines().get(1).by()).isEqualTo("player");
        assertThat(report.lines().get(1).text()).contains("森林").contains("2 个");
        assertThat(report.lines().get(2).text()).startsWith("她猜了").contains("猜中了");
        assertThat(report.lines().get(3).text()).contains("路人的牌");
        assertThat(report.outcome().winner()).isEqualTo("agent");
        assertThat(report.outcome().describe()).isEqualTo("她赢了");
    }

    @Test
    @DisplayName("国际象棋：move_made 的 by 来自事件字段，不靠推断")
    void chess() {
        GameReport report = GameReportFactory.build("chess", null, 3, result(
                "{\"type\":\"game_start\"}",
                "{\"type\":\"move_made\",\"by\":\"player\",\"from\":\"e2\",\"to\":\"e4\",\"san\":\"e4\"}",
                "{\"type\":\"move_made\",\"by\":\"agent\",\"from\":\"e7\",\"to\":\"e5\",\"san\":\"e5\"}",
                "{\"type\":\"game_ended\",\"result\":\"checkmate\",\"winner\":\"agent\"}")
                .events());

        assertThat(report.lines()).extracting(GameReport.Line::kind)
                .containsExactly(Kind.START, Kind.MOVE, Kind.MOVE, Kind.RESULT);
        assertThat(report.lines().get(1).by()).isEqualTo("player");
        assertThat(report.lines().get(1).text()).isEqualTo("他走了 e2→e4（e4）");
        assertThat(report.lines().get(2).text()).isEqualTo("她走了 e7→e5（e5）");
        assertThat(report.outcome().status()).isEqualTo("checkmate");
        assertThat(report.outcome().winner()).isEqualTo("agent");
    }

    @Test
    @DisplayName("蛋糕对决：engine 包里的 claim_made 解包后归属正确")
    void cakeduel() {
        GameReport report = GameReportFactory.build("cakeduel", null, 2, result(
                "{\"type\":\"engine\",\"event\":{\"type\":\"claim_made\",\"player\":0,\"claim\":\"我要一块\"}}",
                "{\"type\":\"engine\",\"event\":{\"type\":\"claim_made\",\"player\":1,\"claim\":\"我也要\"}}",
                "{\"type\":\"game_outcome\",\"outcome\":\"win\"}")
                .events());

        assertThat(report.lines()).extracting(GameReport.Line::by)
                .containsExactly("player", "agent", null);
        assertThat(report.lines().get(0).text()).isEqualTo("他声明了「我要一块」");
        assertThat(report.lines().get(1).text()).isEqualTo("她声明了「我也要」");
        assertThat(report.outcome().winner()).isEqualTo("player");
    }

    @Test
    @DisplayName("你画我猜：guess_submitted 的 correct 是布尔字段，不是文案")
    void pictionary() {
        GameReport report = GameReportFactory.build("pictionary", null, 5, result(
                "{\"type\":\"session_started\"}",
                "{\"type\":\"guess_submitted\",\"by\":\"agent\",\"text\":\"鲸鱼\",\"correct\":true}",
                "{\"type\":\"round_solved\",\"by\":\"agent\",\"word\":\"鲸鱼\"}",
                "{\"type\":\"session_finished\"}")
                .events());

        assertThat(report.lines().get(1).text()).isEqualTo("她猜「鲸鱼」，猜中了");
        assertThat(report.lines().get(2).text()).isEqualTo("「鲸鱼」被猜中");
        assertThat(report.ended()).isTrue();
    }

    @Test
    @DisplayName("toJson 带 kind/outcome，下游不用碰 text")
    void jsonShape() {
        GameReport report = GameReportFactory.build("chess", "w1", 9, result(
                "{\"type\":\"move_made\",\"by\":\"agent\",\"from\":\"a2\",\"to\":\"a4\",\"san\":\"a4\"}",
                "{\"type\":\"game_ended\",\"result\":\"resigned\",\"winner\":\"agent\"}")
                .events());

        JsonNode json = report.toJson();
        assertThat(json.path("type").asString()).isEqualTo("game_report");
        assertThat(json.path("cartridgeId").asString()).isEqualTo("chess");
        assertThat(json.path("worldId").asString()).isEqualTo("w1");
        assertThat(json.path("headVersion").asLong()).isEqualTo(9);
        assertThat(json.path("lines").get(0).path("kind").asString()).isEqualTo("move");
        assertThat(json.path("outcome").path("status").asString()).isEqualTo("resigned");
        assertThat(json.path("outcome").path("winner").asString()).isEqualTo("agent");
    }

    @Test
    @DisplayName("空事件 ⇒ 空战报，且不抛异常")
    void emptyIsQuiet() {
        GameReport report = GameReportFactory.build("codenames", null, 0, result().events());
        assertThat(report.empty()).isTrue();
        assertThat(report.toPromptText()).contains("没有记录到动作");
    }
}
