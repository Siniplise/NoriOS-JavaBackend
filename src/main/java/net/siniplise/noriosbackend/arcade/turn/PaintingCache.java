package net.siniplise.noriosbackend.arcade.turn;

import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import net.siniplise.noriosbackend.game.pictionary.PictionaryCanvas;
import tools.jackson.databind.JsonNode;

/**
 * 玩家笔画的暂存区 —— 补的是「本地模式她看不见画」这个缺口。
 *
 * <h2>为什么需要它</h2>
 * 你画我猜的笔画**只存在前端**：{@code submitStrokeBatch} 到了服务端只回一条 ack
 * （{@code PictionaryEngine#submitStrokeBatch} 明确 {@code committed:false}，不改 state），
 * 所以 {@code gameState.strokes} 永远是空的。
 *
 * <p>Node 版靠 {@code nori_game.js#noteStrokes(cmd)} 把 {@code cmd.batch[].points/color/width}
 * 攒进 {@code this.pic.strokes}（上限 600 笔）再 {@code picKick()} 驱动她猜。这里做同一件事，
 * 只是把结果渲染成 PNG 交给 {@link TurnContext#image()} ——
 * {@code PictionaryTurnPlanner} 已经优先用外部图（它自己会补 {@code data:} 前缀）。
 *
 * <h2>为什么不写进 state</h2>
 * state 是引擎的权威局面，引擎不知道 {@code strokes} 这个字段；往里塞会被下一次
 * {@code dispatch} 的 diff 抹掉或污染 patches。观测数据就该放在观测层。
 */
public final class PaintingCache {

    /** 与 Node 的上限一致：攒够 600 笔就丢最旧的（一场画不可能比这更密）。 */
    static final int MAX_STROKES = 600;

    private final Map<String, List<PictionaryCanvas.Stroke>> byCartridge = new ConcurrentHashMap<>();

    /**
     * 吃一批笔画（对应一条 {@code submitStrokeBatch} 命令）。
     *
     * <p>畸形数据一律静默丢弃：这是观测层，不能因为它把玩家的正常作画弄断。
     */
    public void observe(String cartridgeId, JsonNode cmd) {
        if (cartridgeId == null || cartridgeId.isBlank() || cmd == null) {
            return;
        }
        List<PictionaryCanvas.Stroke> parsed = PictionaryCanvas.parseBatch(cmd.get("batch"));
        if (parsed.isEmpty()) {
            return;
        }
        List<PictionaryCanvas.Stroke> target =
                byCartridge.computeIfAbsent(cartridgeId, k -> new ArrayList<>());
        synchronized (target) {
            target.addAll(parsed);
            while (target.size() > MAX_STROKES) {
                target.remove(0);
            }
        }
    }

    /** 当前累积的笔画数（测试与日志用）。 */
    public int size(String cartridgeId) {
        List<PictionaryCanvas.Stroke> list = byCartridge.get(cartridgeId);
        if (list == null) {
            return 0;
        }
        synchronized (list) {
            return list.size();
        }
    }

    /**
     * 把累积的笔画渲染成 PNG 字节；没笔迹或渲染失败返回 {@code null}
     * （调用方据此保持"没有画面"的旧行为，而不是塞一张空纸）。
     */
    public byte[] pngBytes(String cartridgeId) {
        List<PictionaryCanvas.Stroke> list = byCartridge.get(cartridgeId);
        if (list == null) {
            return null;
        }
        List<PictionaryCanvas.Stroke> copy;
        synchronized (list) {
            copy = List.copyOf(list);
        }
        if (copy.isEmpty()) {
            return null;
        }
        String dataUri = PictionaryCanvas.renderPngDataUri(copy);
        if (dataUri == null || dataUri.isBlank()) {
            return null;
        }
        int comma = dataUri.indexOf(',');
        if (comma < 0 || comma + 1 >= dataUri.length()) {
            return null;
        }
        try {
            return Base64.getDecoder().decode(dataUri.substring(comma + 1));
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /** 新一局/新一轮开始时清掉（同一张画不能跨轮复用）。 */
    public void clear(String cartridgeId) {
        if (cartridgeId != null) {
            byCartridge.remove(cartridgeId);
        }
    }
}
