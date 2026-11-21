package net.siniplise.noriosbackend.arcade;

/**
 * 她的回合出了事，且<b>不该被规则 AI 悄悄顶替</b>。
 *
 * <h2>为什么这是个异常，而不是一条 warn 日志</h2>
 * 以前的规则兜底把"LLM 坏了"降级成"她按规则走了一步"——界面上看起来一切正常，
 * 日志里也没有 error，于是"她怎么突然变笨了"永远查不出来。
 * 现在这条路走不通了：失败必须冒出来，带上排查需要的全部现场。
 *
 * <p>字段尽量自证：只看这一条异常 + 它的日志，就能判断是
 * ①大脑没注入 ②超时 ③回了看不懂的 JSON ④局面本身不合法。
 */
public class ArcadeAgentException extends RuntimeException {

    private final String cartridgeId;
    private final int step;
    private final long headVersion;
    private final String stateSummary;

    public ArcadeAgentException(String cartridgeId, int step, long headVersion,
                                String stateSummary, String message) {
        super(message);
        this.cartridgeId = cartridgeId;
        this.step = step;
        this.headVersion = headVersion;
        this.stateSummary = stateSummary;
    }

    public ArcadeAgentException(String cartridgeId, int step, long headVersion,
                                String stateSummary, String message, Throwable cause) {
        super(message, cause);
        this.cartridgeId = cartridgeId;
        this.step = step;
        this.headVersion = headVersion;
        this.stateSummary = stateSummary;
    }

    public String cartridgeId() {
        return cartridgeId;
    }

    public int step() {
        return step;
    }

    public long headVersion() {
        return headVersion;
    }

    public String stateSummary() {
        return stateSummary;
    }

    /** 一行现场：给日志用，避免调用方忘带参数。 */
    public String scene() {
        return "cartridge=" + cartridgeId + " step=" + step + " headVersion=" + headVersion
                + " state=" + stateSummary;
    }

    /** 局面摘要：截断到 400 字符，够看是什么卡在哪，又不至于把日志淹了。 */
    public static String summarize(Object state) {
        if (state == null) {
            return "null";
        }
        String text = String.valueOf(state);
        return text.length() <= 400 ? text : text.substring(0, 400) + "…";
    }
}
