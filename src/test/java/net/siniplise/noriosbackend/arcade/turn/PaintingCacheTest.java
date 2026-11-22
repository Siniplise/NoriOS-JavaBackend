package net.siniplise.noriosbackend.arcade.turn;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

class PaintingCacheTest {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private static ObjectNode batch(int strokes) {
        ObjectNode cmd = MAPPER.createObjectNode();
        ArrayNode arr = cmd.putArray("batch");
        for (int i = 0; i < strokes; i++) {
            ObjectNode stroke = arr.addObject();
            stroke.put("color", "#222222");
            stroke.put("width", 4);
            ArrayNode pts = stroke.putArray("points");
            pts.addObject().put("x", 0.20 + i * 0.001).put("y", 0.30);
            pts.addObject().put("x", 0.55).put("y", 0.60);
            pts.addObject().put("x", 0.70).put("y", 0.45);
        }
        return cmd;
    }

    @Test
    void accumulatesBatchesAndRendersPng() {
        PaintingCache cache = new PaintingCache();
        cache.observe("pictionary", batch(2));
        cache.observe("pictionary", batch(3));
        assertThat(cache.size("pictionary")).isEqualTo(5);

        byte[] png = cache.pngBytes("pictionary");
        assertThat(png).isNotNull();
        // PNG 魔数：89 50 4E 47
        assertThat(png[0] & 0xFF).isEqualTo(0x89);
        assertThat(png[1] & 0xFF).isEqualTo(0x50);
        assertThat(png[2] & 0xFF).isEqualTo(0x4E);
        assertThat(png[3] & 0xFF).isEqualTo(0x47);
    }

    @Test
    void emptyOrBrokenInputNeverThrows() {
        PaintingCache cache = new PaintingCache();
        cache.observe(null, null);
        cache.observe("pictionary", null);
        cache.observe("pictionary", MAPPER.createObjectNode());        // 没有 batch
        ObjectNode broken = MAPPER.createObjectNode();
        broken.putArray("batch").addObject().put("points", "不是数组");  // 畸形
        cache.observe("pictionary", broken);
        assertThat(cache.size("pictionary")).isZero();
        assertThat(cache.pngBytes("pictionary")).isNull();
    }

    @Test
    void noStrokesMeansNoImage() {
        PaintingCache cache = new PaintingCache();
        assertThat(cache.pngBytes("pictionary")).isNull();
        cache.observe("pictionary", batch(1));
        assertThat(cache.pngBytes("chess")).isNull();   // 别的卡带没有画
        assertThat(cache.pngBytes("pictionary")).isNotNull();
    }

    @Test
    void keepsOnlyTheNewestStrokes() {
        PaintingCache cache = new PaintingCache();
        cache.observe("pictionary", batch(PaintingCache.MAX_STROKES + 40));
        assertThat(cache.size("pictionary")).isEqualTo(PaintingCache.MAX_STROKES);
    }

    @Test
    void clearDropsThePainting() {
        PaintingCache cache = new PaintingCache();
        cache.observe("pictionary", batch(3));
        cache.clear("pictionary");
        assertThat(cache.size("pictionary")).isZero();
        assertThat(cache.pngBytes("pictionary")).isNull();
    }

    @Test
    void cartridgesAreIsolated() {
        PaintingCache cache = new PaintingCache();
        JsonNode cmd = batch(2);
        cache.observe("pictionary", cmd);
        assertThat(cache.size("pictionary")).isEqualTo(2);
        assertThat(cache.size("codenames")).isZero();
    }
}
