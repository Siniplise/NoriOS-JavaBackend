package net.siniplise.noriosbackend.arcade;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 芯片补丁表（`persona/chip.json`）的解析钉子。
 *
 * <p>这里只钉「键怎么推、什么算命中、读数怎么选」—— 通道行为在
 * {@code LocalArcadeWebSocketChipTest} 里钉。
 */
class ChipCatalogTest {

    private static final String TABLE = """
            {
              "_readme": ["运行时只读 chip 表；_title/_note 忽略"],
              "chip": {
                "nori:self": {"display": "检测到主控实例；核心完整", "mood": "happy",
                             "humanized_display": "给 LLM 的话，不该上屏"},
                "browser:browser.page.one": {
                  "gate": {"when": ["virus.cleared"]},
                  "display_stages": [
                    {"text": "节目页;音频轨有数字读音"},
                    {"when": ["cult.zip.downloaded"], "text": "节目页;本机存在加密压缩包"}
                  ]
                },
                "files:file.trainlog.*": {"display": "训练日志;末行有未收尾的括号"},
                "files:file.skeleton": {"_title": "只有骨架", "_note": "还没写读数"},
                "mail:mail.fixed": {"display": "收件箱;一封不请自来的信"}
              }
            }
            """;

    private static Path writeTable(Path dir, String text) throws Exception {
        Path file = dir.resolve("chip.json");
        Files.writeString(file, text);
        return file;
    }

    @Test
    @DisplayName("键推导：appId + ':' + contentKey 去掉自身命名空间")
    void key() {
        assertThat(ChipCatalog.key("browser", "page:browser.x")).isEqualTo("browser:browser.x");
        assertThat(ChipCatalog.key("files", "file:file.qfr_exe")).isEqualTo("files:file.qfr_exe");
        assertThat(ChipCatalog.key("files", "vault:app.cult")).isEqualTo("files:app.cult");
        assertThat(ChipCatalog.key("terminal", "app:terminal")).isEqualTo("terminal:terminal");
        assertThat(ChipCatalog.key("signal", "signal:daniel")).isEqualTo("signal:daniel");
        // nori:self 不带宽泛的自身命名空间：剥掉 `nori:` 之后正好还原成同一个键。
        assertThat(ChipCatalog.key("nori", "nori:self")).isEqualTo("nori:self");
        // 没有前缀时原样接在后面（Node 版同一行为）。
        assertThat(ChipCatalog.key("browser", "browser.page.one")).isEqualTo("browser:browser.page.one");
    }

    @Test
    @DisplayName("命中：display 原样给出（前缀由前端加，这里不加）")
    void hitDisplay(@TempDir Path dir) throws Exception {
        ChipCatalog catalog = ChipCatalog.load(writeTable(dir, TABLE));
        assertThat(catalog.size()).isEqualTo(5);

        ChipCatalog.Scan scan = catalog.resolve(List.of(ChipCatalog.key("nori", "nori:self")), Set.of());
        assertThat(scan).isNotNull();
        assertThat(scan.key()).isEqualTo("nori:self");
        assertThat(scan.text()).isEqualTo("检测到主控实例；核心完整");
    }

    @Test
    @DisplayName("没有这个键 / 只有 _title 骨架 ⇒ 不接管（绝不编读数）")
    void miss(@TempDir Path dir) throws Exception {
        ChipCatalog catalog = ChipCatalog.load(writeTable(dir, TABLE));
        assertThat(catalog.resolve(List.of("browser:browser.unknown"), Set.of())).isNull();
        assertThat(catalog.resolve(List.of("files:file.skeleton"), Set.of())).isNull();
        assertThat(catalog.resolve(List.of(), Set.of())).isNull();
        assertThat(ChipCatalog.empty().resolve(List.of("nori:self"), Set.of())).isNull();
    }

    @Test
    @DisplayName("通配键：`files:file.trainlog.*` 认得前缀，精确键优先")
    void wildcard(@TempDir Path dir) throws Exception {
        ChipCatalog catalog = ChipCatalog.load(writeTable(dir, TABLE));
        ChipCatalog.Scan scan = catalog.resolve(List.of("files:file.trainlog.2025"), Set.of());
        assertThat(scan).isNotNull();
        assertThat(scan.key()).isEqualTo("files:file.trainlog.*");

        // 精确键存在时不被通配抢走（这里是另一个前缀，验证顺序而不是覆盖）。
        assertThat(catalog.resolve(List.of("mail:mail.fixed"), Set.of()).text())
                .isEqualTo("收件箱;一封不请自来的信");
    }

    @Test
    @DisplayName("gate.when 未满足 ⇒ 整条不接管；满足后走 display_stages 的最后一段")
    void gateAndStages(@TempDir Path dir) throws Exception {
        ChipCatalog catalog = ChipCatalog.load(writeTable(dir, TABLE));
        List<String> keys = List.of("browser:browser.page.one");

        assertThat(catalog.resolve(keys, Set.of())).isNull();

        ChipCatalog.Scan opened = catalog.resolve(keys, Set.of("virus.cleared"));
        assertThat(opened).isNotNull();
        assertThat(opened.text()).isEqualTo("节目页;音频轨有数字读音");

        ChipCatalog.Scan advanced = catalog.resolve(keys, Set.of("virus.cleared", "cult.zip.downloaded"));
        assertThat(advanced.text()).isEqualTo("节目页;本机存在加密压缩包");
    }

    @Test
    @DisplayName("补丁表缺失 / JSON 坏了 ⇒ 空表，不抛")
    void brokenTable(@TempDir Path dir) throws Exception {
        assertThat(ChipCatalog.load(dir.resolve("nope.json")).size()).isZero();
        assertThat(ChipCatalog.load(writeTable(dir, "{ not json")).size()).isZero();
        assertThat(ChipCatalog.load(writeTable(dir, "{\"chip\": null}")).size()).isZero();
        assertThat(ChipCatalog.load(null).size()).isZero();
    }
}
