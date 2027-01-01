package net.siniplise.noriosbackend.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.InputStream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 你画我猜画稿的静态覆盖（Q94，用户 m11706「她没画」）。
 *
 * <p>新版前端包漏带 {@code pictionary/} 目录：{@code frontend/assets/GameScreen-CgEXO_XJ.js}
 * 固定从 {@code /pictionary/drawings.json} 取笔画模板，404 时 NoriAutoDrawer 直接空白。
 * frontend/ 不手改（R2），所以用 classpath 资源走 OVERRIDES 覆盖同 URL。
 */
class LocalStaticHandlerPictionaryAssetTest {

    private static final String URL = "/pictionary/drawings.json";

    @Test
    @DisplayName("OVERRIDES 里有画稿，classpath 资源存在且是合法词条 JSON")
    void drawingsOverrideResolvesOnClasspath() throws Exception {
        String resource = LocalStaticHandler.OVERRIDES.get(URL);
        assertThat(resource).isEqualTo("static/pictionary/drawings.json");
        ClassPathResource res = new ClassPathResource(resource);
        assertThat(res.exists()).isTrue();
        try (InputStream in = res.getInputStream()) {
            JsonNode root = JsonMapper.builder().build().readTree(in.readAllBytes());
            assertThat(root.isObject()).isTrue();
            assertThat(root.has("apple")).isTrue();
            assertThat(root.get("apple").isArray()).isTrue();
        }
    }

    @Test
    @DisplayName("画稿路径被判为静态资源（会交给 LocalStaticHandler）")
    void drawingsCountAsStaticPath() {
        assertThat(LocalStaticHandler.isStaticPath(URL)).isTrue();
        assertThat(LocalStaticHandler.isStaticPath("/pictionary/drawings.json")).isTrue();
    }
}
