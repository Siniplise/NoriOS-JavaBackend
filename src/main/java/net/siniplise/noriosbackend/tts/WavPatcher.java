package net.siniplise.noriosbackend.tts;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * 修补流式 WAV 的 RIFF / data 长度字段。
 *
 * <h2>为什么需要</h2>
 * Inworld 的**流式** WAV 输出把 RIFF 与 data 的长度字段写成 {@code 0xFFFFFFFF} 占位
 * （用户自己的示例 `output_stream2.wav` 也是同样问题）。
 * 后果：`wave` 类解析器会读出 44739 秒的荒谬时长，严谨的解码器直接读不出时长。
 * Python 桥当年就是因此在返回前回填（`server.py#patch_wav`），Java 直连后这段逻辑要跟过来。
 *
 * <p>代价与上游一致：WAV 必须拿全才能定长 ⇒ 只有"整段 WAV 端点"需要调用它；
 * 真流式端点用裸 PCM，不需要。
 */
public final class WavPatcher {

    private WavPatcher() {
    }

    /**
     * 把 RIFF/data 的长度字段改成实际长度；不是 WAV 就原样返回（不谎报）。
     *
     * <p>不修改入参：返回新数组（调用方可能还要拿原始字节做日志/度量）。
     */
    public static byte[] patchLengths(byte[] audio) {
        if (audio == null || audio.length < 44
                || !"RIFF".equals(ascii(audio, 0, 4))
                || !"WAVE".equals(ascii(audio, 8, 4))) {
            return audio;
        }
        byte[] out = audio.clone();
        writeLeInt(out, 4, out.length - 8);
        int i = 12;
        while (i + 8 <= out.length) {
            String chunkId = ascii(out, i, 4);
            long size = readLeInt(out, i + 4) & 0xFFFFFFFFL;
            if ("data".equals(chunkId)) {
                writeLeInt(out, i + 4, out.length - (i + 8));
                break;
            }
            if (size == 0xFFFFFFFFL || i + 8 + size > out.length) {
                // 异常长度：停止扫描（与 Python 桥的处理一致，避免越界）
                break;
            }
            i += 8 + (int) size + (int) (size & 1);
        }
        return out;
    }

    private static String ascii(byte[] b, int offset, int len) {
        return new String(b, offset, len, java.nio.charset.StandardCharsets.US_ASCII);
    }

    private static long readLeInt(byte[] b, int offset) {
        return ByteBuffer.wrap(b, offset, 4).order(ByteOrder.LITTLE_ENDIAN).getInt();
    }

    private static void writeLeInt(byte[] b, int offset, long value) {
        ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN).putInt(offset, (int) value);
    }
}
