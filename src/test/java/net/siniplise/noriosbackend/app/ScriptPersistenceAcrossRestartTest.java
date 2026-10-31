package net.siniplise.noriosbackend.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import net.siniplise.noriosbackend.script.ScriptTable;
import net.siniplise.noriosbackend.store.SqliteScriptStateStore;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 重启后状态还在 —— 这就是 store 存在的理由。
 *
 * <p>之前台词闸门只在内存里：进程一重启，所有一次性 beat 都会重说一遍
 * （"欢迎回来，我等你好久了" 每次启动都说）。这个测试就是钉这件事。
 */
class ScriptPersistenceAcrossRestartTest {

    private static ScriptTable fixture() {
        try (var in = ScriptPersistenceAcrossRestartTest.class
                .getResourceAsStream("/script/fixture-beats.json")) {
            return ScriptTable.parse(new String(in.readAllBytes(), StandardCharsets.UTF_8));
        } catch (java.io.IOException e) {
            throw new IllegalStateException("读测试台词表失败", e);
        }
    }

    @Test
    @DisplayName("★ 重启 = 新一局：冷开场台词**会**重说（这是有意的），但记忆卡绝不重写")
    void coldOpenReplaysButMemoryDoesNot(@TempDir Path dir) throws Exception {
        Path db = dir.resolve("state.db");

        // 第一次运行：开机说一次冷开场；封印解除写一张记忆卡
        SqliteScriptStateStore store1 = new SqliteScriptStateStore(db);
        RecordingPersona persona1 = new RecordingPersona();
        SessionRuntime first = new SessionRuntime("s1", null, null, fixture(), persona1, store1);
        try {
            first.onFact("boot.completed").get(5, TimeUnit.SECONDS);
            assertThat(SessionFactMemoryTest.drainWithin(first, 4000))
                    .as("冷开场要说话（且按 delayMs 延后到过场播完）").hasSize(1);
            assertThat(first.onFact("arg.seal_released").get(5, TimeUnit.SECONDS)).isZero();
            assertThat(persona1.writes).as("只记不说：写一张卡").hasSize(1);
        } finally {
            first.close();
            store1.close();
        }

        // 模拟重启：新 store + 新会话，同一个库
        SqliteScriptStateStore store2 = new SqliteScriptStateStore(db);
        RecordingPersona persona2 = new RecordingPersona();
        SessionRuntime second = new SessionRuntime("s2", null, null, fixture(), persona2, store2);
        try {
            second.onFact("boot.completed").get(5, TimeUnit.SECONDS);
            assertThat(SessionFactMemoryTest.drainWithin(second, 4000))
                    .as("重开一局时冷开场要能再说一遍（否则玩家重玩永远听不到第一句）").hasSize(1);

            assertThat(second.onFact("arg.seal_released").get(5, TimeUnit.SECONDS))
                    .as("一次性闸门是持久化的：这条已经放过，不该再放").isZero();
            assertThat(persona2.writes)
                    .as("记忆是一次性知识，不是播放记录 ⇒ 重启不该再建一张卡").isEmpty();
        } finally {
            second.close();
            store2.close();
        }
    }

    /** 记录记忆写入（这里只关心"写没写"，不关心内容）。 */
    private static final class RecordingPersona
            implements net.siniplise.noriosbackend.persona.PersonaClient {
        final java.util.List<net.siniplise.noriosbackend.persona.ScriptLineWrite> writes =
                new java.util.concurrent.CopyOnWriteArrayList<>();

        @Override
        public reactor.core.publisher.Mono<Void> writeScriptLine(
                net.siniplise.noriosbackend.persona.ScriptLineWrite write) {
            writes.add(write);
            return reactor.core.publisher.Mono.empty();
        }

        @Override
        public reactor.core.publisher.Mono<Void> switchAct(int act) {
            return reactor.core.publisher.Mono.empty();
        }

        @Override
        public reactor.core.publisher.Mono<Void> gameNote(String game, int dropped) {
            return reactor.core.publisher.Mono.empty();
        }

        @Override
        public reactor.core.publisher.Mono<String> state() {
            return reactor.core.publisher.Mono.just("{}");
        }
    }

    @Test
    @DisplayName("轮换游标也持久化：重启后从下一句继续，而不是回到第一句")
    void rotationSurvivesRestart(@TempDir Path dir) throws Exception {
        Path db = dir.resolve("state.db");

        SqliteScriptStateStore store1 = new SqliteScriptStateStore(db);
        SessionRuntime first = new SessionRuntime("s1", null, null, fixture(), null, store1);
        try {
            first.onFact("touch.head").get(5, TimeUnit.SECONDS); // 说「一……」
            first.onFact("touch.head").get(5, TimeUnit.SECONDS); // 说「二……」
        } finally {
            first.close();
            store1.close();
        }

        SqliteScriptStateStore store2 = new SqliteScriptStateStore(db);
        SessionRuntime second = new SessionRuntime("s2", null, null, fixture(), null, store2);
        try {
            second.onFact("touch.head").get(5, TimeUnit.SECONDS);
            var lines = second.drainLines().get(5, TimeUnit.SECONDS);
            assertThat(lines).hasSize(1);
            assertThat(lines.get(0).text()).as("重启后应当轮到第三句").isEqualTo("三……");
        } finally {
            second.close();
            store2.close();
        }
    }

    @Test
    @DisplayName("resetStory 也写盘：重建 runtime 后闸门仍是清的")
    void resetIsPersisted(@TempDir Path dir) throws Exception {
        Path db = dir.resolve("state.db");
        SqliteScriptStateStore store = new SqliteScriptStateStore(db);
        SessionRuntime runtime = new SessionRuntime("s", null, null, fixture(), null, store);
        try {
            runtime.onFact("boot.completed").get(5, TimeUnit.SECONDS);
            runtime.resetStory().get(5, TimeUnit.SECONDS);
        } finally {
            runtime.close();
            store.close();
        }

        SqliteScriptStateStore reopened = new SqliteScriptStateStore(db);
        try {
            assertThat(reopened.load().isEmpty()).as("换局后磁盘上也应该是空的").isTrue();
        } finally {
            reopened.close();
        }
    }
}
