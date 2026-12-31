package net.siniplise.noriosbackend.content;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

/**
 * 内容层补偿逻辑。
 *
 * <p>全部是纯函数：给定「世界包里有什么」和「当前事实集合」，答案必须确定。
 * 真实数据取自官方离线包，事实集合用 {@link HashSet} 手工构造 —— 这里要验证的是翻译规则，
 * 不是世界状态机。
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ArtifactHooksTest {

    /** 真实世界包（位置由 {@link net.siniplise.noriosbackend.TestFixtures} 解析，不再写死盘符）。 */
    private static final Path PACK = net.siniplise.noriosbackend.TestFixtures.worldPack().orElse(null);

    private ArtifactHooks hooks;

    /** 空事实集合。 */
    private static final Predicate<String> NONE = f -> false;

    private static Predicate<String> facts(String... known) {
        Set<String> set = new HashSet<>(List.of(known));
        return set::contains;
    }

    @BeforeAll
    void setUp() {
        Assumptions.assumeTrue(PACK != null,
                net.siniplise.noriosbackend.TestFixtures.howToFix("live_world_pack.json"));
        hooks = new ArtifactHooks(new WorldPack(PACK));
    }

    @Nested
    @DisplayName("读补偿")
    class Compensation {

        @Test
        @DisplayName("mail.read 补 mail.<id>.read")
        void mailRead() {
            assertThat(hooks.compensationFacts("mail.read", Map.of("mailId", "mail.advisory"), NONE))
                    .containsExactly("mail.advisory.read");
        }

        @Test
        @DisplayName("file.read 补包里写的 read_fact")
        void fileRead() {
            assertThat(hooks.compensationFacts("file.read", Map.of("fileId", "file.seal_config"), NONE))
                    .containsExactly("file.seal_config.read");
        }

        @Test
        @DisplayName("mail.act2_hinge.read 附带两条同刻事实（pulse / driftnet）——cap_hint 已移走（Q67）")
        void readExtras() {
            assertThat(hooks.compensationFacts("mail.read", Map.of("mailId", "mail.act2_hinge"), NONE))
                    .containsExactly("mail.act2_hinge.read",
                            "pulse.phase_2", "driftnet.phase_mid");
        }

        @Test
        @DisplayName("读《你还好吗？》不再附带《一些发现，关于算力上限》（Q67：改由算力首达上限触发）")
        void capHintNotWithAct2Hinge() {
            assertThat(hooks.compensationFacts("mail.read", Map.of("mailId", "mail.act2_hinge"), NONE))
                    .doesNotContain("mail.cap_hint.unlocked");
        }

        @Test
        @DisplayName("主事实已在 ⇒ 只补还缺的附带事实（不重复发主事实）")
        void extrasOnlyWhenMainPresent() {
            Predicate<String> has = facts("mail.act2_hinge.read", "pulse.phase_2");
            assertThat(hooks.compensationFacts("mail.read", Map.of("mailId", "mail.act2_hinge"), has))
                    .containsExactly("driftnet.phase_mid");
        }

        @Test
        @DisplayName("signal.read 补线程已读 + 线程内消息已读（dm1 兜底 daniel.dm1.read）")
        void signalRead() {
            List<String> out = hooks.compensationFacts("signal.read", Map.of("threadId", "daniel"), NONE);

            assertThat(out).contains("signal.daniel.read", "daniel.dm1.read");
            // 包里消息都没写 read_fact，dm1 是唯一的兜底对象；带上 signal. 前缀就是错的
            assertThat(out).doesNotContain("signal.daniel.dm1.read");
            assertThat(out).hasSize(2);
        }

        @Test
        @DisplayName("signal.read 已读过线程 ⇒ 只剩 dm1")
        void signalReadPartiallyRead() {
            Predicate<String> has = facts("signal.daniel.read");
            assertThat(hooks.compensationFacts("signal.read", Map.of("threadId", "daniel"), has))
                    .containsExactly("daniel.dm1.read");
        }

        @Test
        @DisplayName("signal.read 全读过 ⇒ 空列表")
        void signalReadAllDone() {
            Predicate<String> has = facts("signal.daniel.read", "daniel.dm1.read");
            assertThat(hooks.compensationFacts("signal.read", Map.of("threadId", "daniel"), has)).isEmpty();
        }

        @Test
        @DisplayName("没有 read_fact 的线程 ⇒ 不补（landlord 官方就没有已读事实）")
        void threadWithoutFact() {
            assertThat(hooks.compensationFacts("signal.read", Map.of("threadId", "landlord"), NONE)).isEmpty();
        }

        @Test
        @DisplayName("非读类命令 / 未知工件 ⇒ 空列表")
        void ignoresUnrelated() {
            assertThat(hooks.compensationFacts("chat.send", Map.of("id", "mail.advisory"), NONE)).isEmpty();
            assertThat(hooks.compensationFacts("mail.read", Map.of("mailId", "mail.nope"), NONE)).isEmpty();
            assertThat(hooks.compensationFacts("mail.read", Map.of(), NONE)).isEmpty();
            assertThat(hooks.compensationFacts(null, Map.of("mailId", "mail.advisory"), NONE)).isEmpty();
        }

        @Test
        @DisplayName("id 字段按 mailId → fileId → threadId → messageId → artifactId → lookup_key → id 取")
        void idFieldPriority() {
            assertThat(hooks.compensationFacts("artifact.read",
                    Map.of("mailId", "mail.advisory", "artifactId", "file.seal_config"), NONE))
                    .containsExactly("mail.advisory.read");
            assertThat(hooks.compensationFacts("artifact.read",
                    Map.of("lookup_key", "file.seal_config"), NONE))
                    .containsExactly("file.seal_config.read");
        }
    }

    @Nested
    @DisplayName("工件 id → 事实")
    class ReadFactFor {

        @Test
        @DisplayName("包里有就用包里的")
        void fromPack() {
            assertThat(hooks.readFactFor("mail.advisory")).contains("mail.advisory.read");
            assertThat(hooks.readFactFor("file.cult_truth")).contains("arg.cult_truth");
        }

        @Test
        @DisplayName("包里没有 ⇒ 空（包已加载时不编造事实）")
        void unknownWithLoadedPack() {
            assertThat(hooks.readFactFor("mail.nope")).isEmpty();
            assertThat(hooks.readFactFor("")).isEmpty();
            assertThat(hooks.readFactFor(null)).isEmpty();
        }

        @Test
        @DisplayName("★ 包没加载 ⇒ mail.<x> 兜底成 <x>.read，别的类型不兜底")
        void fallbackWhenPackMissing() {
            ArtifactHooks blind = new ArtifactHooks(new WorldPack(PACK.resolveSibling("no_such_pack_9f3a.json")));
            assertThat(blind.readFactFor("mail.help")).contains("mail.help.read");
            assertThat(blind.readFactFor("file.qfr_exe")).isEmpty();
        }
    }

    @Nested
    @DisplayName("归档区恢复")
    class Recovery {

        @Test
        @DisplayName("★ 没装 QFR ⇒ 一律不恢复（否则 QFR 面板提前亮）")
        void requiresQfrInstalled() {
            assertThat(hooks.recoverable(NONE, Integer.MAX_VALUE)).isEmpty();
        }

        @Test
        @DisplayName("装了 QFR + 算力到位 ⇒ 只恢复阈值已满足的卷")
        void recoversByThreshold() {
            List<String> out = hooks.recoverable(facts("qfr.installed"), 1_000_000);

            assertThat(out).contains("recover.note_2022_a");   // threshold = 1e6
            assertThat(out).doesNotContain("recover.paper_draft");     // threshold = 1e12
            assertThat(out).doesNotContain("recover.datasea_exe");     // 没有 threshold，不由算力驱动
        }

        @Test
        @DisplayName("算力未知（<0）⇒ 不恢复")
        void unknownCompute() {
            assertThat(hooks.recoverable(facts("qfr.installed"), -1)).isEmpty();
        }

        @Test
        @DisplayName("已经恢复过的卷不再返回")
        void skipsAlreadyRecovered() {
            List<String> out = hooks.recoverable(facts("qfr.installed", "recover.note_2022_a"), 1_000_000);
            assertThat(out).doesNotContain("recover.note_2022_a");
        }

        @Test
        @DisplayName("超大阈值（1e31）用 Double 比较，不溢出成负数")
        void hugeThresholdDoesNotOverflow() {
            List<String> out = hooks.recoverable(facts("qfr.installed"), Integer.MAX_VALUE);
            assertThat(out).doesNotContain("recover.trainlog");   // threshold = 1e31
            assertThat(out).contains("recover.note_2022_a");
        }
    }

    @Nested
    @DisplayName("工件信号")
    class Signal {

        @Test
        @DisplayName("四条钩子 + recover.* 前缀")
        void hookTable() {
            assertThat(ArtifactHooks.artifactTypesFor("arg.memory.start")).containsExactly("file");
            assertThat(ArtifactHooks.artifactTypesFor("arg.memory.shown")).containsExactly("file");
            assertThat(ArtifactHooks.artifactTypesFor("arg.cult_truth")).containsExactly("file", "app");
            assertThat(ArtifactHooks.artifactTypesFor("system.repaired")).containsExactly("app");
            assertThat(ArtifactHooks.artifactTypesFor("recover.note_2022_a")).containsExactly("file");
        }

        @Test
        @DisplayName("与工件无关的事实 ⇒ 空（不要为了不存在的工件让客户端白刷一遍）")
        void noHook() {
            assertThat(ArtifactHooks.artifactTypesFor("mail.advisory.read")).isEmpty();
            assertThat(ArtifactHooks.artifactTypesFor("qfr.installed")).isEmpty();
            assertThat(ArtifactHooks.artifactTypesFor(null)).isEmpty();
        }
    }
}
