package net.siniplise.noriosbackend.persona.state;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * state 读写的地基测试：往返、原子性痕迹、无变化跳过、备份、前向兼容。
 *
 * <p>这些行为都是 {@code n_llm.js:200-240} 里踩出来的（P0-3 尤其），
 * 移植时如果"简化"掉任何一条，就会在真机上以"数据莫名消失"的形式复现。
 */
class PersonaStoreTest {

    @TempDir
    Path dir;

    private PersonaStore store() {
        return new PersonaStore(dir.resolve("nori_llm_state.json"), 0);
    }

    @Test
    @DisplayName("空目录 ⇒ fresh 档：v=2、act=0、persona 默认值")
    void freshWhenNoFile() {
        try (PersonaStore store = store()) {
            PersonaState state = store.load();
            assertThat(state.root().path("v").asInt()).isEqualTo(2);
            assertThat(state.act()).isZero();
            assertThat(state.root().path("persona").path("trust").asDouble()).isEqualTo(0.35);
            assertThat(Files.exists(dir.resolve("nori_llm_state.json"))).isFalse();
        }
    }

    @Test
    @DisplayName("save + flush ⇒ 落盘；重新 load 拿到同一份")
    void roundTrip() {
        Path file = dir.resolve("nori_llm_state.json");
        try (PersonaStore store = store()) {
            store.load().setTurns(7).setAct(2);
            store.save();
            store.flush();
        }
        assertThat(Files.exists(file)).isTrue();
        try (PersonaStore again = new PersonaStore(file, 0)) {
            PersonaState state = again.load();
            assertThat(state.turns()).isEqualTo(7);
            assertThat(state.act()).isEqualTo(2);
        }
    }

    @Test
    @DisplayName("内容没变 ⇒ 不写盘（mtime 不动）；主文件被删时仍能重建")
    void skipWhenUnchangedButRebuildIfMissing() throws Exception {
        Path file = dir.resolve("nori_llm_state.json");
        Path bak = dir.resolve("nori_llm_state.json.bak");
        try (PersonaStore store = store()) {
            store.load().setTurns(1);
            store.save();
            store.flush();
            var first = Files.getLastModifiedTime(file);

            Thread.sleep(15);
            store.save();
            store.flush();
            assertThat(Files.getLastModifiedTime(file)).isEqualTo(first);

            // 第二次真正改动 ⇒ 旧主文件进 .bak
            store.state().setTurns(2);
            store.save();
            store.flush();
            assertThat(Files.getLastModifiedTime(file).toMillis()).isGreaterThan(first.toMillis());
            assertThat(Files.exists(bak)).isTrue();
            assertThat(Files.readString(bak, StandardCharsets.UTF_8)).contains("\"turns\":1");
        }
    }

    @Test
    @DisplayName("主文件被外部删掉 ⇒ 下一次写盘重建（不能因为'内容没变'永久消失）")
    void rebuildWhenMainFileDeleted() throws Exception {
        Path file = dir.resolve("nori_llm_state.json");
        try (PersonaStore store = store()) {
            store.load().setTurns(3);
            store.save();
            store.flush();
            Files.delete(file);

            store.save();
            store.flush();
            assertThat(Files.exists(file)).isTrue();
            assertThat(Files.readString(file, StandardCharsets.UTF_8)).contains("\"turns\":3");
        }
    }

    @Test
    @DisplayName("v2 档里的未知字段原样保留（Node 侧新加的字段不能丢）")
    void keepsUnknownFields() throws Exception {
        Path file = dir.resolve("nori_llm_state.json");
        Files.writeString(file, """
                {"v":2,"turns":9,"act":1,"gameMood":{"emo":"happy","game":"chess","at":123},
                 "memories":[{"id":"m1","text":"记得"}],"notes":"旧笔记"}
                """, StandardCharsets.UTF_8);
        try (PersonaStore store = new PersonaStore(file, 0)) {
            PersonaState state = store.load();
            assertThat(state.root().path("gameMood").path("emo").asString()).isEqualTo("happy");
            store.save();
            store.flush();
        }
        String after = Files.readString(file, StandardCharsets.UTF_8);
        assertThat(after).contains("\"gameMood\"").contains("\"happy\"");
        assertThat(after).contains("\"memories\"").contains("记得");
    }

    @Test
    @DisplayName("非 v2 档 ⇒ 当新档，不硬合并")
    void ignoresNonV2() throws Exception {
        Path file = dir.resolve("nori_llm_state.json");
        Files.writeString(file, "{\"v\":1,\"turns\":99}", StandardCharsets.UTF_8);
        try (PersonaStore store = new PersonaStore(file, 0)) {
            PersonaState state = store.load();
            assertThat(state.turns()).isZero();
            assertThat(state.root().path("v").asInt()).isEqualTo(2);
        }
    }

    @Test
    @DisplayName("主文件坏 JSON ⇒ 回退 .bak")
    void fallsBackToBak() throws Exception {
        Path file = dir.resolve("nori_llm_state.json");
        Path bak = dir.resolve("nori_llm_state.json.bak");
        Files.writeString(file, "{ 这不是 JSON", StandardCharsets.UTF_8);
        Files.writeString(bak, "{\"v\":2,\"turns\":5}", StandardCharsets.UTF_8);
        try (PersonaStore store = new PersonaStore(file, 0)) {
            PersonaState state = store.load();
            assertThat(state.turns()).isEqualTo(5);
        }
    }
}
