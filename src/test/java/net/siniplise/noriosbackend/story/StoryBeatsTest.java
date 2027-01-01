package net.siniplise.noriosbackend.story;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.LinkedHashSet;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 派生事实表（替服务端补发 fact）。
 *
 * <p>这块的风险不在"能不能发"，而在**乱发**：主线的过场/邮件按顺序解锁，
 * 早发一封会让玩家在还没到那一步时收到后面的信（用户 2026-09-27 报过"开局多了两封"）。
 * 所以每条用例都在钉"什么时候**不该**发"。
 */
class StoryBeatsTest {

    /** 可变的假事实集合。 */
    private static final class FakeFacts implements StoryBeats.Facts {
        final Set<String> facts = new LinkedHashSet<>();
        int maxCompute = -1;

        @Override
        public boolean has(String fact) {
            return fact != null && facts.contains(fact);
        }

        @Override
        public int maxCompute() {
            return maxCompute;
        }
    }

    private final FakeFacts facts = new FakeFacts();
    private final StoryBeats beats = new StoryBeats();

    /** 所有事实都"在 1000 那一刻入库"。 */
    private long srcAt(String fact) {
        return 1_000L;
    }

    @Test
    @DisplayName("表本身检查一遍：fact 都有 guard，带 src 的都有 delayMs")
    void tableIsSane() {
        Set<String> distinct = new LinkedHashSet<>();
        for (StoryBeats.Beat b : StoryBeats.TABLE) {
            assertThat(b.fact()).as("fact 不能为空").isNotBlank();
            assertThat(b.guard()).as("%s 必须有 guard（没有就等于无条件补发）", b.fact()).isNotNull();
            if (b.src() != null) {
                assertThat(b.delayMs()).as("%s 有 src 就该有 delayMs", b.fact()).isPositive();
            }
            distinct.add(b.fact());
        }
        // corrupt.armed 有两条（主路 + 兜底），所以 23 条规则覆盖 22 个 fact
        // （2026-12-31 Q67 新增 mail.cap_hint.unlocked 规则；2027-01-01 Q82 新增 mail.advisory.unlocked 规则）
        assertThat(StoryBeats.TABLE).hasSize(23);
        assertThat(distinct).hasSize(22);
    }

    @Test
    @DisplayName("Q82：第一封《【安全通告】…》在冷开场（session.ready）后 5s 才放")
    void firstAdvisoryMailWaitsAfterSessionReady() {
        facts.facts.add("session.ready");
        // srcAt = 1000，now = 3000 ⇒ 才过 2s，不够 5s
        assertThat(beats.tick(facts, this::srcAt, 3_000L)).isEmpty();
        // now = 6000 ⇒ 过 5s，放行
        assertThat(beats.tick(facts, this::srcAt, 6_000L))
                .extracting(StoryBeats.Fired::fact)
                .containsExactly("mail.advisory.unlocked");
    }

    @Test
    @DisplayName("★ 什么都没发生 ⇒ 一条都不补发（别开局就把主线推完）")
    void nothingHappensNothingFires() {
        assertThat(beats.tick(facts, this::srcAt, 10_000L)).isEmpty();
    }

    @Test
    @DisplayName("算力开启 ⇒ 第一封求助邮件（这封没有 src，只看 guard）")
    void firstMailNeedsCompute() {
        assertThat(beats.tick(facts, this::srcAt, 10_000L)).as("没算力就别解锁").isEmpty();

        facts.facts.add("compute.initialized");
        assertThat(beats.tick(facts, this::srcAt, 10_000L))
                .extracting(StoryBeats.Fired::fact)
                .containsExactly("mail.help.unlocked");
    }

    @Test
    @DisplayName("算力也可以从 idle.maxCompute ≥ 1 来（客户端不一定发 compute.initialized）")
    void firstMailFromMaxCompute() {
        facts.maxCompute = 1;
        assertThat(beats.tick(facts, this::srcAt, 10_000L))
                .extracting(StoryBeats.Fired::fact)
                .containsExactly("mail.help.unlocked");
    }

    @Test
    @DisplayName("★ delayMs 没到就不发（virus.cleared ⇒《你还好吗？》要等 2.5s）")
    void delayIsHonoured() {
        facts.facts.add("virus.cleared");

        assertThat(beats.tick(facts, f -> 10_000L, 10_000L)).isEmpty();
        assertThat(beats.tick(facts, f -> 10_000L, 12_499L)).as("还差 1ms").isEmpty();
        assertThat(beats.tick(facts, f -> 10_000L, 12_500L))
                .extracting(StoryBeats.Fired::fact)
                .containsExactly("mail.act2_hinge.unlocked");
    }

    @Test
    @DisplayName("黑化过场：climax_pending 到了才补 corrupt.armed（120ms）")
    void corruptArmedNeedsPending() {
        assertThat(beats.tick(facts, f -> 0L, 10_000L)).isEmpty();

        facts.facts.add("corrupt.climax_pending");
        assertThat(beats.tick(facts, f -> 9_900L, 10_000L)).as("差 20ms，先不发").isEmpty();
        assertThat(beats.tick(facts, f -> 9_900L, 10_020L))
                .extracting(StoryBeats.Fired::fact)
                .containsExactly("corrupt.armed");
    }

    @Test
    @DisplayName("黑化兜底：三份 doc 都读过 2.5s ⇒ 也补 corrupt.armed")
    void corruptArmedFallback() {
        facts.facts.add("corrupt.doc1.read");
        facts.facts.add("corrupt.doc2.read");
        assertThat(beats.tick(facts, f -> 0L, 60_000L)).as("少一份都不行").isEmpty();

        facts.facts.add("corrupt.doc3.read");
        assertThat(beats.tick(facts, f -> 57_500L, 60_000L))
                .extracting(StoryBeats.Fired::fact)
                .containsExactly("corrupt.armed");
    }

    @Test
    @DisplayName("★ 算力首达上限后 3s 才发《一些发现，关于算力上限》（Q67：不再随读《你还好吗？》附带）")
    void capHintAfterReachingCap() {
        // 读了《你还好吗？》、pulse/driftnet 的附带事实都在，也不该冒出这封
        facts.facts.add("mail.act2_hinge.read");
        facts.facts.add("pulse.phase_2");
        facts.facts.add("driftnet.phase_mid");
        assertThat(beats.tick(facts, this::srcAt, 10_000L))
                .extracting(StoryBeats.Fired::fact)
                .doesNotContain("mail.cap_hint.unlocked");

        facts.facts.add("compute.at_cap");
        assertThat(beats.tick(facts, f -> 10_000L, 12_999L)).as("还差 1ms").isEmpty();
        assertThat(beats.tick(facts, f -> 10_000L, 13_000L))
                .extracting(StoryBeats.Fired::fact)
                .containsExactly("mail.cap_hint.unlocked");
    }

    @Test
    @DisplayName("上限被 fact 抬高但还没到顶：不补发（只认 compute.at_cap，不认 arg.* 本身）")
    void capHintNeedsCapFact() {
        facts.facts.add("arg.seal_released");
        facts.facts.add("compute.initialized");
        assertThat(beats.tick(facts, this::srcAt, 10_000L))
                .extracting(StoryBeats.Fired::fact)
                .doesNotContain("mail.cap_hint.unlocked");
    }

    @Test
    @DisplayName("★ 同一条 fact 只发一次（下一拍不能再发）")
    void firesOnceOnly() {
        facts.facts.add("compute.initialized");
        assertThat(beats.tick(facts, this::srcAt, 10_000L)).hasSize(1);
        assertThat(beats.tick(facts, this::srcAt, 10_100L)).as("已经发过，不该重发").isEmpty();
        assertThat(beats.firedFacts()).containsExactly("mail.help.unlocked");
    }

    @Test
    @DisplayName("已经在 facts 里的 fact 不补发（客户端/服务端已经发过了）")
    void alreadyKnownIsSkipped() {
        facts.facts.add("compute.initialized");
        facts.facts.add("mail.help.unlocked");
        assertThat(beats.tick(facts, this::srcAt, 10_000L)).isEmpty();
    }

    @Test
    @DisplayName("★ 链式：act3.void_open 一开 ⇒ 3s 后威胁邮件、15s 后范式揭晓（各自到点才发）")
    void chainRespectsOwnDelays() {
        facts.facts.add("arg.memory.shown");
        // 800ms 后 void_open
        assertThat(beats.tick(facts, f -> 10_000L, 10_800L))
                .extracting(StoryBeats.Fired::fact)
                .containsExactly("act3.void_open");

        assertThat(beats.tick(facts, f -> 0L, 10_900L)).as("void_open 还没入库，后面的不能发").isEmpty();

        facts.facts.add("act3.void_open");
        // void_open 在 10_800 入库：威胁邮件 +3s = 13_800，范式揭晓 +15s = 25_800
        assertThat(beats.tick(facts, f -> 10_800L, 13_799L)).as("还差 1ms").isEmpty();
        assertThat(beats.tick(facts, f -> 10_800L, 13_800L))
                .extracting(StoryBeats.Fired::fact)
                .containsExactly("mail.futurum_threat.unlocked");
        assertThat(beats.tick(facts, f -> 10_800L, 25_800L))
                .extracting(StoryBeats.Fired::fact)
                .containsExactly("act3.paradigm_reveal.due");
    }

    @Test
    @DisplayName("外源通道要 5 份材料齐才补（少一份都不能打通）")
    void honeypotNeedsAllFive() {
        for (int i = 0; i < 4; i++) {
            facts.facts.add(StoryBeats.DIRT5.get(i));
        }
        assertThat(beats.tick(facts, f -> 0L, 60_000L)).isEmpty();

        facts.facts.add("dirt.maggie");
        assertThat(beats.tick(facts, f -> 59_200L, 60_000L))
                .extracting(StoryBeats.Fired::fact)
                .containsExactly("arg.honeypot_access");
    }

    @Test
    @DisplayName("nextDueInMs：有在等的给出剩余时间，已过点给 0（空闲时不排定时器）")
    void nextDue() {
        assertThat(beats.nextDueInMs(facts, this::srcAt, 10_000L)).isZero();

        facts.facts.add("virus.cleared");
        assertThat(beats.nextDueInMs(facts, f -> 9_000L, 10_000L)).isEqualTo(1_500L);
        assertThat(beats.nextDueInMs(facts, f -> 9_000L, 12_000L)).isZero();
    }

    @Test
    @DisplayName("adopt：读档时把存档里的事实也当作已发过（不重发）")
    void adoptFromSave() {
        beats.adopt(Set.of("compute.initialized", "mail.help.unlocked"));
        facts.facts.add("compute.initialized");
        assertThat(beats.tick(facts, this::srcAt, 10_000L)).isEmpty();
    }
}
