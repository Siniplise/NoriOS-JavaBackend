package net.siniplise.noriosbackend.persona.prompt;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import net.siniplise.noriosbackend.persona.PromptFixtures;
import net.siniplise.noriosbackend.persona.memory.Retriever;
import net.siniplise.noriosbackend.persona.state.PersonaState;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import tools.jackson.databind.JsonNode;

/**
 * 整条 system 的拼装：块顺序、空块、副作用、人格原文的加载与兜底。
 *
 * <h2>这条链最容易出的两种错</h2>
 * <ol>
 *   <li><b>顺序错</b>：状态块跑到身份锚点后面，她就会把"此刻有点不安"当成身份。
 *       所以这里用 {@code indexOf} 逐个断言相对位置，而不是只断言"包含"。</li>
 *   <li><b>人格原文悄悄变成兜底句</b>：兜底只有一句话，跑起来不报错、她也能回话，
 *       但整个人的厚度没了。所以"缺失 → fallback=true"必须是可断言的返回值。</li>
 * </ol>
 */
class PromptBuilderTest {

    private static PromptBuilder builder(PersonaState s, Path personaDir, String personaText)
            throws IOException {
        if (personaText != null) {
            Path f = personaDir.resolve("prompts").resolve("public").resolve("personality_prompt.md");
            Files.createDirectories(f.getParent());
            Files.writeString(f, personaText, StandardCharsets.UTF_8);
        }
        Retriever r = new Retriever(s, () -> PromptFixtures.FIX_NOW, () -> PromptFixtures.FIX_RANDOM);
        return PromptBuilder.create(s, personaDir, r, "Siniplise", false);
    }

    @Test
    @DisplayName("assemble：按位置拼块，null/空串整块丢掉，块间固定两个换行")
    void assembleKeepsOrderAndDropsEmpty() {
        assertThat(PromptBuilder.assemble("a", null, "", "b")).isEqualTo("a\n\nb");
        assertThat(PromptBuilder.assemble(null, "")).isEmpty();
        assertThat(PromptBuilder.assemble("only")).isEqualTo("only");
    }

    @Test
    @DisplayName("build：状态块在前、契约与说话习惯在中、人格原文与身份锚点在后、他的话收尾")
    void buildKeepsBlockOrder(@TempDir Path dir) throws IOException {
        PersonaState s = PromptFixtures.state();
        PromptBuilder b = builder(s, dir, "【人格原文夹具】");

        PromptBuilder.Built built = b.build("他今天在忙什么", "【枢纽状态】棋局进行中");

        String sys = built.system();
        String notes = PromptText.NOTES_HEADER + s.notes();
        int iNotes = sys.indexOf(notes);
        int iCard = sys.indexOf("【你对眼前这个人的印象");
        int iPersona = sys.indexOf("【你此刻的人格状态");
        int iMemory = sys.indexOf("【此刻想起的事");
        int iWorking = sys.indexOf("【最近的对话】");
        int iHub = sys.indexOf("【枢纽状态】棋局进行中");
        int iContract = sys.indexOf(PromptText.CONTRACT);
        int iStyle = sys.indexOf(PromptText.STYLE);
        int iPersonaText = sys.indexOf(PromptText.PERSONA_HEADER + "【人格原文夹具】");
        int iAnchor = sys.indexOf(PromptText.ANCHOR);
        int iUser = sys.indexOf(PromptText.USER_HEADER + "他今天在忙什么");

        assertThat(List.of(iNotes, iCard, iPersona, iMemory, iWorking, iHub,
                iContract, iStyle, iPersonaText, iAnchor, iUser))
                .doesNotContain(-1)
                .isSorted();
        assertThat(sys).endsWith(PromptText.USER_HEADER + "他今天在忙什么");
        // 块之间是空行，不是单个换行
        assertThat(sys).contains("\n\n【枢纽状态】棋局进行中\n\n" + PromptText.CONTRACT);
    }

    @Test
    @DisplayName("build：召回结果写回 _lastHits（字段序 m,score,sem,emo,kwh），且 m 指向真卡")
    void buildPersistsLastHits(@TempDir Path dir) throws IOException {
        PersonaState s = PromptFixtures.state();
        PromptBuilder b = builder(s, dir, "【人格原文】");

        PromptBuilder.Built built = b.build("他今天在忙什么", null);

        JsonNode lastHits = s.lastHits();
        assertThat(lastHits.isArray()).isTrue();
        assertThat(lastHits).hasSize(4);
        assertThat(built.retrieval().hits()).hasSize(4);

        JsonNode first = lastHits.get(0);
        assertThat(propertyNames(first))
                .containsExactly("m", "score", "sem", "emo", "kwh");
        assertThat(first.path("m").path("id").asString()).isEqualTo("m1");
        assertThat(first.path("score").asDouble())
                .isCloseTo(built.retrieval().hits().get(0).score(), org.assertj.core.data.Offset.offset(1e-12));

        // m 是同一张卡的引用：rememberCard 加计数时 memories 里那份也要变
        assertThat(first.path("m")).isSameAs(s.memories().get(0));
    }

    @Test
    @DisplayName("build：notes 为空时不出现标准记忆块（而不是一个空标题）")
    void buildOmitsEmptyNotes(@TempDir Path dir) throws IOException {
        PersonaState s = PromptFixtures.state();
        s.setNotes("");
        PromptBuilder b = builder(s, dir, "【人格原文】");

        assertThat(b.build("在吗", null).system()).doesNotContain(PromptText.NOTES_HEADER);
    }

    @Test
    @DisplayName("messages()：只有一条 system，role 与 content 都是 LlmClient 认的字段")
    void messagesShape(@TempDir Path dir) throws IOException {
        PromptBuilder b = builder(PromptFixtures.state(), dir, "【人格原文】");
        List<Map<String, Object>> msgs = b.buildMessages("在吗", null);
        assertThat(msgs).hasSize(1);
        assertThat(msgs.get(0)).containsEntry("role", "system");
        assertThat((String) msgs.get(0).get("content")).startsWith(PromptText.NOTES_HEADER);
    }

    @Test
    @DisplayName("loadPersona：默认路径读到文件时 fallback=false，读不到时用兜底句并标记 fallback")
    void loadPersonaFallsBackWithoutFile(@TempDir Path dir) throws IOException {
        PromptBuilder.PersonaSource ok = PromptBuilder.loadPersona(dir, false, "Siniplise");
        assertThat(ok.fallback()).isTrue();
        assertThat(ok.text()).isEqualTo(PromptText.personaFallback("Siniplise"));

        Files.createDirectories(dir.resolve("prompts").resolve("public"));
        Files.writeString(dir.resolve("prompts").resolve("public").resolve("personality_prompt.md"),
                "【真人格】", StandardCharsets.UTF_8);
        PromptBuilder.PersonaSource fromFile = PromptBuilder.loadPersona(dir, false, "Siniplise");
        assertThat(fromFile.fallback()).isFalse();
        assertThat(fromFile.text()).isEqualTo("【真人格】");
    }

    @Test
    @DisplayName("loadPersona：legacy 开关读 V4.4，且它不会在默认路径缺失时被自动回退使用")
    void legacyPersonaIsOptInOnly(@TempDir Path dir) throws IOException {
        Files.writeString(dir.resolve("Nori System Prompt V4.4.md"), "【V4.4】", StandardCharsets.UTF_8);

        assertThat(PromptBuilder.loadPersona(dir, true, "Siniplise").text()).isEqualTo("【V4.4】");
        // 默认路径：V4.4 就在旁边也不许用
        PromptBuilder.PersonaSource def = PromptBuilder.loadPersona(dir, false, "Siniplise");
        assertThat(def.fallback()).isTrue();
        assertThat(def.text()).isNotEqualTo("【V4.4】");
    }

    private static List<String> propertyNames(JsonNode node) {
        List<String> names = new java.util.ArrayList<>();
        node.properties().forEach(e -> names.add(e.getKey()));
        return names;
    }
}
