package net.siniplise.noriosbackend.tts;

/**
 * TTS 侧的显式错误：带上 HTTP 状态与上游原话，便于区分「没起 / 没 key / 合成失败」。
 *
 * <p>契约（见 {@link TtsClient}）：失败必须**抛带可读原因的异常**，
 * 不要静默降级成"空音频"—— 静默降级的后果是「她不说话但也没报错」，比崩掉更难查。
 */
public class TtsException extends RuntimeException {

    public TtsException(String message) {
        super(message);
    }
}
