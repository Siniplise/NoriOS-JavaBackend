package net.siniplise.noriosbackend.game.driver;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 局面快照的增量应用。
 *
 * <p>这套用例存在的理由很具体：**cakeduel 原本"她完全不动"**，根因就是只认
 * {@code path=="/gameState"} 的整块替换。上游对这条卡带推的是子路径增量
 * （{@code /gameState/phase} 之类），于是我们一个字段都拿不到，判定直接放弃，
 * 日志却只说一句"这一帧没有 /gameState"——看起来像上游没给局面。
 *
 * <p>所以每条用例都在钉一个"上游真的会这么推"的形状，而不是为了凑覆盖率。
 */
class GameStatePatcherTest {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private static JsonNode json(String text) {
        return MAPPER.readTree(text);
    }

    private static JsonNode transition(String patchesJson) {
        return json("{\"patches\":" + patchesJson + "}");
    }

    @Test
    @DisplayName("整块替换：path=/gameState ⇒ 快照整体换成新值")
    void wholeReplace() {
        JsonNode cache = json("{\"phase\":\"attack\",\"players\":[]}");
        var r = GameStatePatcher.apply(cache, transition(
                "[{\"op\":\"replace\",\"path\":\"/gameState\",\"value\":{\"phase\":\"block\",\"x\":1}}]"));

        assertThat(r.changed()).isTrue();
        assertThat(r.state().get("phase").asString()).isEqualTo("block");
        assertThat(r.state().get("x").asInt()).isEqualTo(1);
        assertThat(r.paths()).containsExactly("/gameState");
    }

    @Test
    @DisplayName("★ 子路径增量：/gameState/phase ⇒ 只改这一项，其余字段保留")
    void subPathKeepsRest() {
        JsonNode cache = json("{\"phase\":\"attack\",\"attackerIndex\":0,\"players\":[]}");
        var r = GameStatePatcher.apply(cache, transition(
                "[{\"op\":\"replace\",\"path\":\"/gameState/phase\",\"value\":\"block\"}]"));

        assertThat(r.changed()).isTrue();
        assertThat(r.state().get("phase").asString()).isEqualTo("block");
        assertThat(r.state().get("attackerIndex").asInt()).as("没被 patch 的字段必须留着").isZero();
    }

    @Test
    @DisplayName("★ 数组下标子路径：/gameState/players/1/hand ⇒ 只换她的手牌")
    void arrayIndexSubPath() {
        JsonNode cache = json("{\"players\":[{\"hand\":[1,2]},{\"hand\":[3]}]}");
        var r = GameStatePatcher.apply(cache, transition(
                "[{\"op\":\"replace\",\"path\":\"/gameState/players/1/hand\",\"value\":[7,8,9]}]"));

        assertThat(r.changed()).isTrue();
        assertThat(r.state().at("/players/1/hand").size()).isEqualTo(3);
        assertThat(r.state().at("/players/1/hand/0").asInt()).isEqualTo(7);
        assertThat(r.state().at("/players/0/hand/0").asInt()).as("另一个玩家不该被动").isEqualTo(1);
    }

    @Test
    @DisplayName("remove：牌从手牌里消失必须真的从快照里消失")
    void removeKey() {
        JsonNode cache = json("{\"phase\":\"attack\",\"attackingClaim\":{\"claim\":\"wolfy\"}}");
        var r = GameStatePatcher.apply(cache, transition(
                "[{\"op\":\"remove\",\"path\":\"/gameState/attackingClaim\"}]"));

        assertThat(r.changed()).isTrue();
        assertThat(r.state().has("attackingClaim")).isFalse();
        assertThat(r.state().get("phase").asString()).isEqualTo("attack");
    }

    @Test
    @DisplayName("整块替换也认嵌套路径：/runtimes/0/state/gameState")
    void nestedWholeReplace() {
        var r = GameStatePatcher.apply(null, transition(
                "[{\"op\":\"replace\",\"path\":\"/runtimes/0/state/gameState\",\"value\":{\"phase\":\"pick\"}}]"));

        assertThat(r.changed()).isTrue();
        assertThat(r.state().get("phase").asString()).isEqualTo("pick");
    }

    @Test
    @DisplayName("不相干的 patch 不碰快照（/settings/playerSide 不是局面）")
    void ignoresUnrelated() {
        JsonNode cache = json("{\"phase\":\"attack\"}");
        var r = GameStatePatcher.apply(cache, transition(
                "[{\"op\":\"replace\",\"path\":\"/settings/playerSide\",\"value\":\"black\"}]"));

        assertThat(r.changed()).isFalse();
        assertThat(r.paths()).as("与局面无关的 patch 不该进 paths").isEmpty();
        assertThat(r.state()).as("快照原样返回").isSameAs(cache);
    }

    @Test
    @DisplayName("★ 蛋糕对决的整块局面叫 /game（没有 gameState 这层）")
    void cakeduelWholeGame() {
        // 实测（2026-11-14）：cakeduel 的 state 顶层键是 config/game/settings/tutorial/lastError，
        // 开局 transition 推 patches=[/config, /game, /settings] —— 一个 /gameState 都没有。
        // 老实现只认 gameState ⇒ 判定"还没收到过局面" ⇒ 整局她一动不动。
        var r = GameStatePatcher.apply(null, transition(
                "[{\"op\":\"replace\",\"path\":\"/game\",\"value\":{\"phase\":\"attack\",\"attackerIndex\":0}}]"));

        assertThat(r.changed()).as("/game 必须被认成局面").isTrue();
        assertThat(r.state().get("phase").asString()).isEqualTo("attack");
        assertThat(r.state().get("attackerIndex").asInt()).isZero();
    }

    @Test
    @DisplayName("蛋糕的子路径增量：/game/phase 只改这一项")
    void cakeduelSubPath() {
        JsonNode cache = json("{\"phase\":\"attack\",\"attackerIndex\":0,\"players\":[]}");
        var r = GameStatePatcher.apply(cache, transition(
                "[{\"op\":\"replace\",\"path\":\"/game/phase\",\"value\":\"block\"}]"));

        assertThat(r.changed()).isTrue();
        assertThat(r.state().get("phase").asString()).isEqualTo("block");
        assertThat(r.state().get("attackerIndex").asInt()).as("其余字段必须保留").isZero();
    }

    @Test
    @DisplayName("★ /gameState/phase 不能被 game 抢先命中（长键优先）")
    void gameStateWinsOverGame() {
        // 两个键同时是前缀：若按"先找到谁"就会选 game，pointer 变成 "State/phase" ⇒
        // 落不下去，而且看起来像上游数据坏了。
        JsonNode cache = json("{\"phase\":\"opening\"}");
        var r = GameStatePatcher.apply(cache, transition(
                "[{\"op\":\"replace\",\"path\":\"/gameState/phase\",\"value\":\"endgame\"}]"));

        assertThat(r.changed()).isTrue();
        assertThat(r.state().get("phase").asString()).isEqualTo("endgame");
    }

    @Test
    @DisplayName("按**段**匹配：/gameStateExtra 不是 gameState 的子路径")
    void segmentMatchOnly() {
        JsonNode cache = json("{\"phase\":\"attack\"}");
        var r = GameStatePatcher.apply(cache, transition(
                "[{\"op\":\"replace\",\"path\":\"/gameStateExtra/x\",\"value\":1}]"));

        assertThat(r.changed()).as("不能被 indexOf 误命中").isFalse();
    }

    @Test
    @DisplayName("没有底座时先到增量 ⇒ 记成'落不下去'而不是假装成功")
    void subPathWithoutBase() {
        var r = GameStatePatcher.apply(null, transition(
                "[{\"op\":\"replace\",\"path\":\"/gameState/phase\",\"value\":\"block\"}]"));

        assertThat(r.state()).isNull();
        // 记进 paths 是为了让真机日志能看出"上游是先发增量的"，否则又是无从归因
        assertThat(r.paths()).singleElement().asString().contains("无底座");
    }

    @Test
    @DisplayName("不改入参：快照是不可变语义，调用方可以放心拿着旧值比对")
    void purity() {
        JsonNode cache = json("{\"phase\":\"attack\",\"players\":[{\"hand\":[1]}]}");
        String before = cache.toString();

        GameStatePatcher.apply(cache, transition(
                "[{\"op\":\"replace\",\"path\":\"/gameState/phase\",\"value\":\"block\"}]"));

        assertThat(cache.toString()).isEqualTo(before);
    }

    @Test
    @DisplayName("一帧多条 patch 按顺序生效（先整块、后增量）")
    void multiplePatchesInOrder() {
        var r = GameStatePatcher.apply(null, transition("[" +
                "{\"op\":\"replace\",\"path\":\"/gameState\",\"value\":{\"phase\":\"attack\",\"attackerIndex\":1}}," +
                "{\"op\":\"replace\",\"path\":\"/gameState/phase\",\"value\":\"review\"}" +
                "]"));

        assertThat(r.changed()).isTrue();
        assertThat(r.state().get("phase").asString()).isEqualTo("review");
        assertThat(r.state().get("attackerIndex").asInt()).isEqualTo(1);
        assertThat(r.paths()).hasSize(2);
    }

    @Test
    @DisplayName("数组下标越界不扩容：宁可这条落空，也不要造出上游没有的元素")
    void arrayOutOfRange() {
        JsonNode cache = json("{\"players\":[{\"hand\":[1]}]}");
        var r = GameStatePatcher.apply(cache, transition(
                "[{\"op\":\"replace\",\"path\":\"/gameState/players/3/hand\",\"value\":[9]}]"));

        assertThat(r.changed()).isFalse();
        assertThat(r.state().at("/players").size()).as("没有被撑大").isEqualTo(1);
        assertThat(r.paths()).singleElement().asString().contains("落不下去");
    }
}
