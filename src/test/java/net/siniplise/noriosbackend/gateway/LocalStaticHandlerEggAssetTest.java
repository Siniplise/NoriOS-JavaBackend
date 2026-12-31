package net.siniplise.noriosbackend.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;

/**
 * 彩蛋视频的静态覆盖（用户 m08870）：/egg/never-gonna-give-you-up.mp4 走 OVERRIDES，
 * 由 classpath 托管，不依赖 frontend/ 目录（R2 不入库）。
 */
class LocalStaticHandlerEggAssetTest {

    private static final String URL = "/egg/never-gonna-give-you-up.mp4";

    @Test
    @DisplayName("OVERRIDES 里有彩蛋视频，classpath 资源存在且是 mp4")
    void eggVideoOverrideResolvesOnClasspath() {
        String resource = LocalStaticHandler.OVERRIDES.get(URL);
        assertThat(resource).isEqualTo("static/egg/never-gonna-give-you-up.mp4");
        ClassPathResource res = new ClassPathResource(resource);
        assertThat(res.exists()).isTrue();
        assertThat(res.getFilename()).endsWith(".mp4");
    }

    @Test
    @DisplayName("带扩展名的 /egg/... 路径被判为静态资源（会交给 LocalStaticHandler）")
    void eggVideoCountsAsStaticPath() {
        assertThat(LocalStaticHandler.isStaticPath(URL)).isTrue();
    }
}
