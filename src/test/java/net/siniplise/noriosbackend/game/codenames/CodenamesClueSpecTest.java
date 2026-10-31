package net.siniplise.noriosbackend.game.codenames;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

/**
 * 「她给提示词」这一侧。
 *
 * <p>重点钉三件事：
 * <ol>
 *   <li><b>取哪一侧的 key</b>：{@code key[她]} 的 {@code AGENT} 项 = 要引他去找的词
 *       （JS 里用户当面定过的语义，和直觉相反，见类注释）；</li>
 *   <li><b>没有目标就不给词</b>：他没得找了 ⇒ 这回合本来就不该她说话；</li>
 *   <li><b>发出去的一定过引擎校验</b>：含空格/数字/棋盘词都会被静默拒掉，必须先本地判。</li>
 * </ol>
 */
class CodenamesClueSpecTest {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private static final String GS = """
            {"board":[{"text":"苹果"},{"text":"月亮"},{"text":"辣椒"},{"text":"螺丝"},{"text":"水母"}],
             "cells":[{"solvedBy":null},{"solvedBy":null},{"solvedBy":null},{"solvedBy":null},{"solvedBy":null}],
             "history":[],"phase":"NORMAL","whoseTurnToGive":"agent",
             "key":{"A":["NEUTRAL","AGENT","ASSASSIN","NEUTRAL","NEUTRAL"],
                    "B":["AGENT","NEUTRAL","NEUTRAL","AGENT","ASSASSIN"]}}
            """;

    private static CodenamesClueSpec spec(String side) {
        return CodenamesClueSpec.from(MAPPER.readTree(GS), side);
    }

    @Test
    @DisplayName("★ 取 key[她] 的 AGENT 项当目标（B 侧 = 苹果、螺丝）")
    void targetsFromHerSide() {
        CodenamesClueSpec s = spec("B");
        assertThat(s).isNotNull();
        assertThat(s.targets()).containsExactly("苹果", "螺丝");
        assertThat(s.assassins()).containsExactly("水母");
    }

    @Test
    @DisplayName("换一侧地图也跟着换（A 侧 = 月亮）")
    void targetsFollowSide() {
        CodenamesClueSpec s = spec("A");
        assertThat(s).isNotNull();
        assertThat(s.targets()).containsExactly("月亮");
        assertThat(s.assassins()).containsExactly("辣椒");
    }

    @Test
    @DisplayName("已翻开的词不算目标（没必要再引他去看）")
    void solvedTargetsExcluded() {
        String gs = GS.replace("{\"solvedBy\":null},{\"solvedBy\":null},{\"solvedBy\":null},"
                + "{\"solvedBy\":null},{\"solvedBy\":null}",
                "{\"solvedBy\":\"player\"},{\"solvedBy\":null},{\"solvedBy\":null},"
                        + "{\"solvedBy\":\"player\"},{\"solvedBy\":null}");
        CodenamesClueSpec s = CodenamesClueSpec.from(MAPPER.readTree(gs), "B");
        assertThat(s).as("她的两个目标都被翻开了 ⇒ 不必给词").isNull();
    }

    @Test
    @DisplayName("key 里没有这一侧 ⇒ 返回 null（宁可不说，也不要指错把怪兽引出来）")
    void unknownSide() {
        assertThat(CodenamesClueSpec.from(MAPPER.readTree(GS), "C")).isNull();
    }

    @Test
    @DisplayName("没有 board/key ⇒ null")
    void noBoard() {
        assertThat(CodenamesClueSpec.from(MAPPER.readTree("{\"phase\":\"NORMAL\"}"), "B")).isNull();
        assertThat(CodenamesClueSpec.from(null, "B")).isNull();
    }

    @Test
    @DisplayName("observation 必须画出地图并声明「他看不到这些标记」")
    void observationShowsMap() {
        String obs = spec("B").observation();
        assertThat(obs).contains("你的地图").contains("他屏幕上没有这些标记");
        assertThat(obs).contains("★").contains("X");
        assertThat(obs).contains("苹果").contains("螺丝");
        assertThat(obs).as("怪兽要点名").contains("水母");
    }

    @Test
    @DisplayName("合法提示词原样通过，count 超范围被夹到 1~9")
    void normalizeKeepsValid() {
        CodenamesClueSpec s = spec("B");
        assertThat(s.normalize("水果", 3).word()).isEqualTo("水果");
        assertThat(s.normalize("水果", 3).count()).isEqualTo(3);
        assertThat(s.normalize("水果", 0).count()).isEqualTo(1);
        assertThat(s.normalize("水果", 99).count()).isEqualTo(9);
    }

    @Test
    @DisplayName("★ 棋盘上的词 / 含空格 / 含数字 ⇒ 换兜底词（引擎会静默拒掉）")
    void normalizeReplacesIllegal() {
        CodenamesClueSpec s = spec("B");
        // 棋盘词
        assertThat(s.problem("苹果")).isNotNull();
        assertThat(s.normalize("苹果", 1).word()).isNotEqualTo("苹果");
        // 空格与数字
        assertThat(s.problem("水 果")).isNotNull();
        assertThat(s.problem("水果2")).isNotNull();
        assertThat(s.normalize("水果 2", 1).word()).isNotEqualTo("水果 2");
        // 大小写不敏感（引擎先 upper 再比）
        assertThat(CodenamesClueSpec.from(MAPPER.readTree("""
                {"board":[{"text":"Apple"}],"cells":[{"solvedBy":null}],"key":{"B":["AGENT"]}}
                """), "B").problem("apple")).as("引擎是 upper 后比的").isNotNull();
    }

    @Test
    @DisplayName("引号/空白会被剥掉（模型爱加「」）")
    void stripsQuotes() {
        CodenamesClueSpec s = spec("B");
        assertThat(s.normalize("「水果」", 1).word()).isEqualTo("水果");
        assertThat(s.normalize(" 水果 ", 1).word()).isEqualTo("水果");
    }

    @Test
    @DisplayName("兜底词自己撞棋盘时继续找下一个（不会交出非法词）")
    void fallbackSkipsBoardWords() {
        // 把兜底词表前几个都塞进棋盘，逼它往后找
        StringBuilder board = new StringBuilder();
        String[] words = {"词语", "东西", "事情"};
        for (int i = 0; i < words.length; i++) {
            if (i > 0) {
                board.append(',');
            }
            board.append("{\"text\":\"").append(words[i]).append("\"}");
        }
        String gs = "{\"board\":[" + board + ",{\"text\":\"目标\"}],"
                + "\"cells\":[{\"solvedBy\":null},{\"solvedBy\":null},{\"solvedBy\":null},{\"solvedBy\":null}],"
                + "\"key\":{\"B\":[\"NEUTRAL\",\"NEUTRAL\",\"NEUTRAL\",\"AGENT\"]}}";
        CodenamesClueSpec s = CodenamesClueSpec.from(MAPPER.readTree(gs), "B");
        assertThat(s).isNotNull();
        CodenamesPosition.Clue c = s.normalize("目标", 1);   // 撞棋盘 ⇒ 走兜底
        assertThat(c).isNotNull();
        assertThat(c.word()).isNotIn("目标", "词语", "东西", "事情");
    }

    @Test
    @DisplayName("clueMode=true：服务端据此按「给提示词」解析 clue")
    void requestUsesClueMode() {
        var req = spec("B").toRequest("");
        assertThat(req.clueMode()).isTrue();
        assertThat(req.game()).isEqualTo("codenames");
        assertThat(req.maxActions()).isEqualTo(1);
        assertThat(req.legalIds()).containsExactly("clue");
    }
}
