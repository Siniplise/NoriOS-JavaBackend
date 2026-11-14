package net.siniplise.noriosbackend.mod;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * mod 加载器的容错。
 *
 * <h2>为什么这里几乎全在测"失败"</h2>
 * 这个类最重要的性质不是"能加载成功的 mod"，而是**加载失败的 mod 不影响主程序**。
 * 一个第三方 jar 里可能有错版本、缺依赖、构造器抛异常、甚至 LinkageError；
 * 任何一种漏出去，都会让 NoriOS 起不来 —— 而用户只是丢了个可选插件进去。
 *
 * <p>所以这里刻意不搭 Spring 上下文（那会掩盖"启动被拖垮"这个问题），
 * 直接 new 出来测行为。
 */
class ModRegistryTest {

    @Test
    @DisplayName("没有 mods 目录 ⇒ 正常启动，零失败（默认状态不该报错）")
    void noModsDirIsFine(@TempDir Path tmp) {
        ModRegistry reg = new ModRegistry(tmp.resolve("nope"));
        assertThat(reg.loadedModIds()).isEmpty();
        assertThat(reg.failures()).as("没有目录是正常状态，不该记成失败").isEmpty();
    }

    @Test
    @DisplayName("空目录 ⇒ 什么都不加载，也不报错")
    void emptyDirIsFine(@TempDir Path mods) {
        ModRegistry reg = new ModRegistry(mods);
        assertThat(reg.loadedModIds()).isEmpty();
        assertThat(reg.failures()).isEmpty();
    }

    @Test
    @DisplayName("★ 不是 jar 的文件被忽略（目录里放个 readme 不该导致失败）")
    void ignoresNonJar(@TempDir Path mods) throws Exception {
        Files.writeString(mods.resolve("README.txt"), "hello");
        ModRegistry reg = new ModRegistry(mods);
        assertThat(reg.failures()).as("非 jar 文件不参与加载").isEmpty();
    }

    @Test
    @DisplayName("★★ 坏 jar 不能把主程序弄死：只记一条失败")
    void brokenJarIsIsolated(@TempDir Path mods) throws Exception {
        // 随便写点字节当 jar：真正解析时会失败
        Files.write(mods.resolve("broken.jar"), new byte[]{1, 2, 3, 4});
        ModRegistry reg = new ModRegistry(mods);

        assertThat(reg.loadedModIds()).isEmpty();
        assertThat(reg.failures())
                .as("坏 jar 必须变成一条可查的失败记录，而不是异常逃出去把启动流程带挂")
                .hasSize(1);
        assertThat(reg.failures().get(0).source()).contains("broken.jar");
    }

    @Test
    @DisplayName("★ 没声明实现的 jar ⇒ 报没有 META-INF/services，不是静默忽略")
    void jarWithoutServiceDeclaration(@TempDir Path mods) throws Exception {
        // 造一个合法但空的 zip（没有 services 声明）
        Path jar = mods.resolve("empty.jar");
        try (var zos = new java.util.zip.ZipOutputStream(Files.newOutputStream(jar))) {
            zos.putNextEntry(new java.util.zip.ZipEntry("a.txt"));
            zos.write("x".getBytes());
            zos.closeEntry();
        }
        ModRegistry reg = new ModRegistry(mods);

        assertThat(reg.loadedModIds()).isEmpty();
        assertThat(reg.failures()).hasSize(1);
        assertThat(reg.failures().get(0).reason())
                .as("要说清是没声明实现，否则作者会以为是加载器坏了")
                .contains("META-INF/services");
    }

    @Test
    @DisplayName("snapshot 把三样东西都暴露出来（管理端要能看见失败原因）")
    void snapshotExposesFailures(@TempDir Path mods) throws Exception {
        Files.write(mods.resolve("broken.jar"), new byte[]{0, 0, 0});
        ModRegistry reg = new ModRegistry(mods);

        var snap = reg.snapshot();
        assertThat(snap).containsKeys("apiVersion", "mods", "cartridges",
                "turnPolicies", "staticRoots", "failures");
        assertThat(snap.get("apiVersion")).isEqualTo(NoriMod.API_VERSION);
        assertThat((java.util.List<?>) snap.get("failures")).hasSize(1);
    }

    @Test
    @DisplayName("查不存在的卡带 ⇒ null（调用方据此回退内置硬编码分支）")
    void unknownCartridgeReturnsNull(@TempDir Path mods) {
        ModRegistry reg = new ModRegistry(mods);
        assertThat(reg.cartridge("cakeduel")).isNull();
        assertThat(reg.turnPolicy("cakeduel")).isNull();
        assertThat(reg.staticRoot("nori.forge.demo")).isNull();
    }
}
