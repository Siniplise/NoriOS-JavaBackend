package net.siniplise.noriosbackend.tts;

/**
 * PCM16LE 响度归一化：把 Inworld 合成出来的「偏小」语音抬到正常可听音量。
 *
 * <p>实测（2026-12-25，golden-turtle-7011__nori_-_test / inworld-tts-2）：
 * 32kHz PCM 峰值约 0.27、RMS 约 -25.2 dBFS；48kHz 峰值约 0.40、RMS 约 -24.1 dBFS。
 * 前端再乘 masterVolume（默认 80%）与语音音量（最大 100%），所以设置拉满仍偏小。
 *
 * <p>策略：按 RMS 归一到 {@link #TARGET_RMS}（-16 dBFS），增益上限 {@link #MAX_GAIN}（约 +18 dB），
 * 并用 {@link #PEAK_CEILING}（0.98）做峰值保护，避免削波。静音段（全 0）原样返回。
 */
final class PcmNormalizer {

    /** 目标 RMS：-16 dBFS，接近常见语音素材的响度。 */
    static final double TARGET_RMS = Math.pow(10, -16.0 / 20.0);
    /** 最大增益：约 +18 dB，防止把极小的底噪放大成噪声。 */
    static final double MAX_GAIN = 8.0;
    /** 峰值上限，留 2% 余量。 */
    static final double PEAK_CEILING = 0.98;

    private PcmNormalizer() {}

    /** 输入裸 PCM16LE，返回归一化后的新数组；长度不变（奇数尾字节原样保留）。 */
    static byte[] normalize16le(byte[] pcm) {
        if (pcm == null || pcm.length < 2) {
            return pcm;
        }
        int n = pcm.length / 2;
        short[] s = new short[n];
        double sumSq = 0;
        int peak = 0;
        for (int i = 0; i < n; i++) {
            short v = (short) ((pcm[2 * i] & 0xFF) | (pcm[2 * i + 1] << 8));
            s[i] = v;
            sumSq += (double) v * v;
            int a = Math.abs((int) v);
            if (a > peak) {
                peak = a;
            }
        }
        double rms = Math.sqrt(sumSq / n) / 32768.0;
        double peakNorm = peak / 32768.0;
        if (rms < 1e-6 || peakNorm < 1e-6) {
            return pcm;
        }
        double gain = TARGET_RMS / rms;
        if (gain > MAX_GAIN) {
            gain = MAX_GAIN;
        }
        if (peakNorm * gain > PEAK_CEILING) {
            gain = PEAK_CEILING / peakNorm;
        }
        if (gain <= 1.0 + 1e-9) {
            return pcm;
        }
        byte[] out = new byte[pcm.length];
        for (int i = 0; i < n; i++) {
            int v = (int) Math.round(s[i] * gain);
            if (v > 32767) {
                v = 32767;
            } else if (v < -32768) {
                v = -32768;
            }
            out[2 * i] = (byte) (v & 0xFF);
            out[2 * i + 1] = (byte) ((v >> 8) & 0xFF);
        }
        if (pcm.length % 2 == 1) {
            out[pcm.length - 1] = pcm[pcm.length - 1];
        }
        return out;
    }
}
