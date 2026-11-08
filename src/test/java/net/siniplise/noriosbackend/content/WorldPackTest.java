package net.siniplise.noriosbackend.content;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 世界包内容层索引。
 *
 * <p>断言全部取自真实的 {@code live_world_pack.json}（官方离线抓包），不造假数据 ——
 * 造一个「理想包」只能证明代码符合我以为的格式，证明不了它符合官方格式。
 * 包不在本机时整组跳过（{@link Assumptions}），而不是让 CI 红。
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class WorldPackTest {

    private static final Logger log = LoggerFactory.getLogger(WorldPackTest.class);

    /**
     * 真实世界包的位置。
     *
     * <p>以前写死一条 Windows 绝对路径；工作区搬到 Linux 后它不存在，
     * 整组用例静默跳过 43 例 —— 看起来"全绿"，实际等于没验证。
     * 现在交给 {@link net.siniplise.noriosbackend.TestFixtures} 按
     * 参数 → 环境变量 → 若干候选位置 去解析。
     */
    private static final Path PACK = net.siniplise.noriosbackend.TestFixtures.worldPack().orElse(null);

    private WorldPack pack;

    @BeforeAll
    void loadRealPack() {
        Assumptions.assumeTrue(PACK != null,
                net.siniplise.noriosbackend.TestFixtures.howToFix("live_world_pack.json"));
        pack = new WorldPack(PACK);
        log.info("真实世界包规模：artFacts={} fileGates={} fileDownloads={} threadFacts={} threadMsgs={} "
                        + "msgFacts={} recoveryCodes={}",
                pack.artFacts().size(), pack.fileGates().size(), pack.fileDownloads().size(),
                pack.threadFacts().size(), pack.threadMsgs().size(), pack.msgFacts().size(),
                pack.recoveryCodes().size());
    }

    @Nested
    @DisplayName("加载")
    class Loading {

        @Test
        @DisplayName("四类工件都派生出了非空索引")
        void derivesNonEmptyIndexes() {
            assertThat(pack.loaded()).isTrue();
            assertThat(pack.artFacts()).isNotEmpty();
            assertThat(pack.fileGates()).isNotEmpty();
            assertThat(pack.threadFacts()).isNotEmpty();
            assertThat(pack.threadMsgs()).isNotEmpty();
            assertThat(pack.recoveryCodes()).isNotEmpty();
            assertThat(pack.fileDownloads()).isNotEmpty();
        }

        @Test
        @DisplayName("读信事实：mail.advisory → mail.advisory.read")
        void readFact() {
            assertThat(pack.artFacts()).containsEntry("mail.advisory", "mail.advisory.read");
        }

        @Test
        @DisplayName("本地自造工件 file.cult_truth → arg.cult_truth（包里没有这个文件）")
        void cultFile() {
            assertThat(pack.artFacts()).containsEntry("file.cult_truth", "arg.cult_truth");
        }

        @Test
        @DisplayName("密封卷：recover_when 与 threshold 一起派生；无 threshold 的记为 null")
        void gates() {
            assertThat(pack.fileGates())
                    .containsEntry("file.note_2022_a", new WorldPack.Gate("recover.note_2022_a", 1_000_000d))
                    .containsEntry("file.datasea_exe", new WorldPack.Gate("recover.datasea_exe", null));
        }

        @Test
        @DisplayName("恢复码只取「消息」段（XXXX-XXXX-XXXX-XXXX），邮箱段/GetHub 段不算")
        void recoveryCodes() {
            assertThat(pack.recoveryCodes()).contains("7K4P-2WQ9-6ZTM-1XAH", "F2GP-7KLV-3CXA-6ZQB");
            // 邮箱段是空格分隔，GetHub 段是三段一组；混进来就说明段过滤失效了
            assertThat(pack.recoveryCodes()).hasSize(6);
        }

        @Test
        @DisplayName("临时密码来自 variables.signalTempPassword")
        void tempPassword() {
            assertThat(pack.tempPassword()).isNotBlank();
        }

        @Test
        @DisplayName("解锁批次 = 最早的 signal 工件 surfacedAt + 5 分钟余量")
        void sigUnlockBatch() {
            // 包里 signal_thread/message 最早的 surfacedAt 是 1790415935980，dm1 更晚（1790417690065）
            assertThat(pack.sigUnlockBatch()).isEqualTo(1790416235980L);
        }

        @Test
        @DisplayName("线程已读事实：daniel → signal.daniel.read")
        void threadFact() {
            assertThat(pack.threadFacts()).containsEntry("daniel", "signal.daniel.read");
        }

        @Test
        @DisplayName("包缺失 ⇒ 空包 + loaded=false + 不抛")
        void missingPackDegrades() {
            assertThatCode(() -> {
                WorldPack empty = new WorldPack(PACK.resolveSibling("no_such_pack_9f3a.json"));
                assertThat(empty.loaded()).isFalse();
                assertThat(empty.artFacts()).isEmpty();
                assertThat(empty.sigUnlockBatch()).isZero();
            }).doesNotThrowAnyException();
        }

        @Test
        @DisplayName("包内容不是 JSON ⇒ 也是空包，不抛")
        void brokenPackDegrades(@TempDir Path dir) throws Exception {
            Path bad = dir.resolve("bad.json");
            Files.writeString(bad, "{ not json");
            WorldPack empty = new WorldPack(bad);
            assertThat(empty.loaded()).isFalse();
        }
    }

    @Nested
    @DisplayName("文件名匹配（逐条对齐 Node 版）")
    class NameMatching {

        @Test
        @DisplayName("dlNorm：小写 + 剥一层扩展名 + 抹掉非字母数字")
        void norm() {
            assertThat(WorldPack.dlNorm("QFR-9000.exe")).isEqualTo("qfr9000");
            assertThat(WorldPack.dlNorm("FT-CLR-Q3-311.pdf")).isEqualTo("ftclrq3311");
        }

        @Test
        @DisplayName("dlNorm：纯中文名归一化为空（账户恢复码靠 display_path 子串识别，不走文件名匹配）")
        void normDropsChinese() {
            assertThat(WorldPack.dlNorm("账户恢复码.txt")).isEmpty();
        }

        @Test
        @DisplayName("dlNameEq：附件名与文件名互相包含即算同一个")
        void nameEq() {
            assertThat(WorldPack.dlNameEq("QFR-9000.exe", "QFR-9000.exe")).isTrue();
            assertThat(WorldPack.dlNameEq("附件_QFR-9000.exe", "QFR-9000.exe")).isTrue();
            assertThat(WorldPack.dlNameEq("FT-CLR-Q3-311.pdf", "子午线邮报-撤稿往来.pdf")).isFalse();
        }

        @Test
        @DisplayName("★ dlNameEq 没有长度下限（上游行为）：单字符名会误命中，保持对齐")
        void nameEqHasNoLengthFloor() {
            // F公司.txt 归一化只剩 "f"，而 qfr9000 含 f ⇒ 会被判定为同一个文件。
            // 这是上游 loadArtifactFacts 的实际行为，加长度下限会改变哪些文件可下载，故照抄。
            assertThat(WorldPack.dlNameEq("F公司.txt", "QFR-9000.exe")).isTrue();
        }

        @Test
        @DisplayName("dlMatchFact：stem 至少 3 位、文件名至少 4 位才参与包含判断")
        void matchFact() {
            assertThat(WorldPack.dlMatchFact("qfr", "file.qfr_exe", "QFR-9000.exe")).isTrue();
            assertThat(WorldPack.dlMatchFact("ftclr", "file.ft_clr_311", "FT-CLR-Q3-311.pdf")).isTrue();
            assertThat(WorldPack.dlMatchFact("qf", "file.qfr_exe", "QFR-9000.exe")).as("stem < 3 位").isFalse();
            assertThat(WorldPack.dlMatchFact("zzz", "file.qfr_exe", "QFR-9000.exe")).isFalse();
        }

        @Test
        @DisplayName("dlTokens：丢掉 < 4 位的词与格式词（pdf/exe/txt…）")
        void tokens() {
            // qfr(3) 与 exe(格式词) 都被丢，只剩 9000
            assertThat(WorldPack.dlTokens("QFR-9000.exe")).containsExactly("9000");
            // dive 是 4 位、不在 DL_STOP 里 ⇒ 保留；只有 pdf 被丢
            assertThat(WorldPack.dlTokens("deep-dive-consent-review.pdf"))
                    .containsExactly("deep", "dive", "consent", "review");
        }
    }

    @Nested
    @DisplayName("下载事实")
    class Downloads {

        @Test
        @DisplayName("邮件附件名 ↔ 文件工件名：QFR-9000.exe / FT-CLR-Q3-311.pdf")
        void fromMailAttachments() {
            assertThat(pack.fileDownloads())
                    .containsEntry("file.qfr_exe", "qfr.downloaded")
                    .containsEntry("file.ft_clr_311", "ftclr.downloaded");
        }

        @Test
        @DisplayName("官方包没写、由我们补的三条弗图姆云共享 PDF")
        void futurumSupplements() {
            assertThat(pack.fileDownloads())
                    .containsEntry("file.futurum_unk", "futurum.doc3.downloaded")
                    .containsEntry("file.futurum_aleph_obs", "futurum.doc2.downloaded")
                    .containsEntry("file.futurum_si_eval", "futurum.doc1.downloaded");
        }

        @Test
        @DisplayName("file.paper_pdf 在包里就不补 paper.downloaded（与上游的 has 判断一致）")
        void paperPdf() {
            assertThat(pack.fileDownloads()).containsEntry("file.paper_pdf", "paper.downloaded");
        }
    }

    @Test
    @DisplayName("遍历上限 9 层且按 id 去重：同一个 id 只认第一次出现")
    void dedupeById(@TempDir Path dir) throws Exception {
        Path f = dir.resolve("pack.json");
        Files.writeString(f, """
                {"a":[{"id":"mail.x","type":"mail","data":{"read_fact":"first.read"}},
                      {"id":"mail.x","type":"mail","data":{"read_fact":"second.read"}}]}
                """);
        WorldPack p = new WorldPack(f);
        assertThat(p.artFacts()).containsOnlyKeys("mail.x", "file.cult_truth");
        assertThat(p.artFacts()).containsEntry("mail.x", "first.read");
    }

    @Test
    @DisplayName("ART_KINDS 之外的 id+data 对象不进读/下载事实表")
    void ignoresNonArtifactKinds(@TempDir Path dir) throws Exception {
        Path f = dir.resolve("pack.json");
        Files.writeString(f, """
                {"pages":[{"id":"page.1","type":"browser_page","data":{"read_fact":"nope.read"}}]}
                """);
        assertThat(new WorldPack(f).artFacts()).doesNotContainKey("page.1");
    }

    @Test
    @DisplayName("没有任何信号工件时 sigUnlockBatch 为 0（不加余量）")
    void noSignalArtifacts(@TempDir Path dir) throws Exception {
        Path f = dir.resolve("pack.json");
        Files.writeString(f, "{\"files\":[]}");
        assertThat(new WorldPack(f).sigUnlockBatch()).isZero();
    }

    @Test
    @DisplayName("视图不可变：外部改不动内部状态")
    void immutableViews() {
        assertThat(pack.artFacts()).isUnmodifiable();
        assertThat(pack.threadMsgs()).isUnmodifiable();
        assertThat(pack.recoveryCodes()).isUnmodifiable();
        assertThat(pack.threadMsgs().get("daniel")).isNotNull();
        assertThat(List.copyOf(pack.threadMsgs().get("daniel"))).contains("signal.daniel.dm1");
    }
}
