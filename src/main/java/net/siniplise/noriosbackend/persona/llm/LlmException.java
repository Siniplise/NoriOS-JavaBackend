package net.siniplise.noriosbackend.persona.llm;

/**
 * LLM 出口的错误。分两类，运维看 {@link #kind()} 就知道该查哪：
 *
 * <ul>
 *   <li>{@code NO_KEY}：根本没配 key —— 不是上游问题，是部署问题</li>
 *   <li>{@code UPSTREAM}：上游返回非 2xx（带状态码与前 200 字符响应体）</li>
 *   <li>{@code TIMEOUT}：等超时（默认不设超时的路径不会出现这个）</li>
 *   <li>{@code BAD_BODY}：2xx 但响应不是预期的 JSON 形状</li>
 * </ul>
 *
 * <p>为什么要分类而不是一律 {@code RuntimeException}：人格服务的"她变笨了"
 * 在过去无法区分是 key 过期、上游 5xx、还是解析失败 —— 三类处理方式完全不同。
 */
public class LlmException extends RuntimeException {

    public enum Kind {
        NO_KEY,
        UPSTREAM,
        TIMEOUT,
        BAD_BODY
    }

    private final Kind kind;
    private final int status;

    private LlmException(Kind kind, int status, String message, Throwable cause) {
        super(message, cause);
        this.kind = kind;
        this.status = status;
    }

    public static LlmException noKey(String envName, String filePath) {
        return new LlmException(Kind.NO_KEY, 0,
                "LLM 未配置密钥：设置环境变量 " + envName
                        + (filePath == null ? "" : "，或把 key 写进 " + filePath),
                null);
    }

    public static LlmException upstream(int status, String body) {
        return new LlmException(Kind.UPSTREAM, status,
                "LLM 上游返回 " + status + "：" + clip(body), null);
    }

    public static LlmException timeout(long timeoutMs) {
        return new LlmException(Kind.TIMEOUT, 0, "LLM 上游超时（" + timeoutMs + "ms）", null);
    }

    public static LlmException badBody(String why, String body) {
        return new LlmException(Kind.BAD_BODY, 0,
                "LLM 响应无法解析（" + why + "）：" + clip(body), null);
    }

    public Kind kind() {
        return kind;
    }

    /** 仅 {@link Kind#UPSTREAM} 有意义；其它为 0。 */
    public int status() {
        return status;
    }

    private static String clip(String s) {
        if (s == null) {
            return "";
        }
        String t = s.strip();
        return t.length() <= 200 ? t : t.substring(0, 200) + "…";
    }
}
