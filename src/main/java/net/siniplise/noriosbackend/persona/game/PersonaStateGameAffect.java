package net.siniplise.noriosbackend.persona.game;

import java.util.Set;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import net.siniplise.noriosbackend.persona.memory.EmotionSpace;
import net.siniplise.noriosbackend.persona.state.PersonaState;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * 对局情绪落点：{@code n_llm.js:855-870 applyGameAffect} 的 Java 版。
 *
 * <p>原来 {@link net.siniplise.noriosbackend.persona.web.PersonaGameController}
 * 把 {@code GameAffect} 传成 {@code null}，于是对局只写 {@code gameLog}、
 * 不进 {@code working}/{@code affect}、也不动 mood —— 聊天里她"不记得刚玩过什么"。
 * 这个实现把那条通路接上：情绪进 affect 轨迹、对局过程进 working、
 * valence/arousal 按 0.28 混合、偶尔换 mood（20s 节流）。</p>
 */
public final class PersonaStateGameAffect implements PersonaGameTurn.GameAffect {

    /** affect 轨迹上限（{@code n_llm.js} 同值）。 */
    private static final int AFFECT_CAP = 400;
    /** working 上限（{@code n_llm.js} 同值）。 */
    private static final int WORKING_CAP = 24;
    /** working 里每条的截断长度。 */
    private static final int TEXT_CAP = 80;
    /** valence/arousal 混合权重。 */
    private static final double BLEND = 0.28;
    /** mood 同步节流。 */
    private static final long DEFAULT_MOOD_MS = 20_000L;
    /** 允许直接写进 {@code persona.mood} 的标签（{@code MOOD_OK}）。 */
    private static final Set<String> MOOD_OK = Set.of(
            "happy", "excited", "sad", "fearful", "doubtful", "surprised", "dizzy", "serious", "neutral");

    private final PersonaState state;
    private final Runnable persist;
    private final LongSupplier clock;
    private final long moodMs;
    private final Consumer<String> log;

    public PersonaStateGameAffect(PersonaState state, Runnable persist) {
        this(state, persist, System::currentTimeMillis, DEFAULT_MOOD_MS, message -> {
        });
    }

    public PersonaStateGameAffect(PersonaState state, Runnable persist, LongSupplier clock, long moodMs,
                                  Consumer<String> log) {
        this.state = state;
        this.persist = persist == null ? () -> {
        } : persist;
        this.clock = clock == null ? System::currentTimeMillis : clock;
        this.moodMs = moodMs;
        this.log = log == null ? message -> {
        } : log;
    }

    @Override
    public void apply(String emotion, String userText, String noriText, String game) {
        String emo = PersonaGameTurn.normEmo(emotion);
        if (emo == null || emo.isEmpty()) {
            emo = "neutral";
        }
        long now = clock.getAsLong();
        ObjectNode root = (ObjectNode) state.root();

        ArrayNode affect = state.affect();
        ObjectNode item = affect.addObject();
        item.put("turn", state.turns());
        item.put("emo", emo);
        item.put("at", now);
        item.put("src", "game");
        item.put("game", game == null ? "" : game);
        while (affect.size() > AFFECT_CAP) {
            affect.remove(0);
        }

        String writeUser = userText == null ? "" : userText;
        String writeNori = noriText == null ? "" : noriText.replace("\n", " ");
        if (!writeUser.isBlank() || !writeNori.isBlank()) {
            ArrayNode working = state.working();
            ObjectNode w = working.addObject();
            w.put("u", clip(writeUser));
            w.put("a", clip(writeNori));
            w.put("e", emo);
            w.put("at", now);
            w.put("src", "game");
            while (working.size() > WORKING_CAP) {
                working.remove(0);
            }
        }

        double[] base = EmotionSpace.vaOf(emo);
        state.setValence(round3(state.valence() * (1 - BLEND) + base[0] * BLEND));
        state.setArousal(round3(state.arousal() * (1 - BLEND) + base[1] * BLEND));

        ObjectNode gameMood = root.putObject("gameMood");
        gameMood.put("emo", emo);
        gameMood.put("game", game == null ? "" : game);
        gameMood.put("at", now);

        String mood = emo;
        if ("angry".equals(emo) || "disgusted".equals(emo)) {
            mood = "doubtful";
        }
        long moodAt = root.path("moodAt").asLong(0);
        if (!"neutral".equals(emo) && MOOD_OK.contains(mood) && now - moodAt > moodMs) {
            state.persona().put("mood", mood);
            root.put("moodAt", now);
        }

        persist.run();
        log.accept("persona-game: affect sync emo=" + emo + " valence=" + state.valence()
                + " arousal=" + state.arousal() + " mood=" + state.persona().path("mood").asString(""));
    }

    private static String clip(String text) {
        String flat = text.replace("\r", "");
        return flat.length() > TEXT_CAP ? flat.substring(0, TEXT_CAP) : flat;
    }

    private static double round3(double value) {
        return Math.round(value * 1000.0) / 1000.0;
    }
}
