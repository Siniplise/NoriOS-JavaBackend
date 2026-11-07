package net.siniplise.noriosbackend.save;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import java.util.Set;
import net.siniplise.noriosbackend.speech.SpeechQueue;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

/**
 * 存档 schema 2。
 *
 * <p>升版本只有一个理由：**旧档必须还能读**。所以第一条用例就是"v1 的 JSON 塞进新结构"。
 * 其它几条钉的是这版新增的三件事：窗口布局、记忆 uuid、待播台词。
 */
class SaveGameV2Test {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private static SaveGame.Session session() {
        return new SaveGame.Session("idle", null, false, 3L, List.of("boot.completed"));
    }

    private static SaveGame.Script script() {
        return new SaveGame.Script(Map.of("s1_desktop", 1L), Map.of(), Set.of());
    }

    @Test
    @DisplayName("★ v1 旧档（没有 ui 段）仍然能读：ui 自动变成空布局，不抛异常")
    void readsV1WithoutUi() {
        String v1 = """
                {"schemaVersion":1,"slot":1,"savedAt":"2026-10-31T21:03:08Z",
                 "app":{"name":"nori-backend","version":"0.1.0-SNAPSHOT"},
                 "game":{"upstream":"","bundle":"unknown","exe":""},
                 "session":{"phase":"idle","cartridge":null,"ended":false,"seq":0,"facts":[]},
                 "script":{"done":{},"rotation":{},"memoryWritten":[]},
                 "speech":{"pending":[],"epoch":0},
                 "persona":{"provider":"","stateDigest":"","note":"老档"}}
                """;
        SaveGame game = MAPPER.readValue(v1, SaveGame.class);

        assertThat(game).isNotNull();
        assertThat(game.readableByThisVersion()).isTrue();
        assertThat(game.ui()).as("缺 ui 段时要补成空布局").isEqualTo(SaveGame.Ui.empty());
        assertThat(game.persona().memoryId()).as("老档没挂记忆").isNull();
        assertThat(game.speech().pending()).isEmpty();
    }

    @Test
    @DisplayName("窗口布局：坐标是归一化比例，能原样往返")
    void uiRoundTrip() {
        var ui = new SaveGame.Ui(List.of(
                new SaveGame.Ui.Window("mail", "mail", 0.12, 0.08, 0.42, 0.60, 7, false, false),
                new SaveGame.Ui.Window("explorer", "explorer", 0.55, 0.30, 0.30, 0.40, 9, true, true)),
                "explorer");
        SaveGame game = SaveGame.of(1, "test", "u", "unknown", "exe",
                session(), script(), new SaveGame.Speech(List.of(), 0),
                SaveGame.PersonaRef.detached("p", "", "note"), ui);

        assertThat(game.schemaVersion()).isEqualTo(SaveGame.CURRENT_SCHEMA);

        SaveGame back = MAPPER.readValue(MAPPER.writeValueAsString(game), SaveGame.class);
        assertThat(back.ui().focused()).isEqualTo("explorer");
        assertThat(back.ui().windows()).hasSize(2);
        assertThat(back.ui().windows().get(0).x()).isEqualTo(0.12);
        assertThat(back.ui().windows().get(1).minimized()).isTrue();
        assertThat(back.ui().windows().get(1).tearoff()).isTrue();
    }

    @Test
    @DisplayName("★ 待播台词终于会被写进存档（以前永远是空数组）")
    void speechPendingIsReal() {
        var queue = new SpeechQueue();
        queue.enqueue(new SpeechQueue.Line("q1", 1, 2, "第一句", "happy"));
        queue.enqueue(new SpeechQueue.Line("q1", 2, 2, "第二句", "neutral"));

        var speech = SaveGame.Speech.fromLines(queue.snapshotPending(), 42L);

        assertThat(speech.pending()).hasSize(2);
        assertThat(speech.pending().get(0).text()).isEqualTo("第一句");
        assertThat(speech.pending().get(1).qpart()).isEqualTo(2);
        assertThat(speech.epoch()).isEqualTo(42L);
        // 快照是只读的：队列本身没被取走
        assertThat(queue.pendingCount()).isEqualTo(2);
    }

    @Test
    @DisplayName("待播台词：空队列也给一个空列表，不是 null（JSON 里不该出现 null）")
    void speechEmptyIsList() {
        var speech = SaveGame.Speech.fromLines(List.of(), 0L);
        assertThat(speech.pending()).isNotNull().isEmpty();
    }

    @Test
    @DisplayName("memoryId 存在 persona 段里，且不和 slug 绑死")
    void memoryIdTravelsWithSave() {
        SaveGame game = SaveGame.of(1, "test", "u", "unknown", "exe", session(), script(),
                new SaveGame.Speech(List.of(), 0),
                new SaveGame.PersonaRef("25503", "sha256:abc", "note", "deadbeef"));

        SaveGame back = MAPPER.readValue(MAPPER.writeValueAsString(game), SaveGame.class);
        assertThat(back.persona().memoryId()).isEqualTo("deadbeef");
    }
}
