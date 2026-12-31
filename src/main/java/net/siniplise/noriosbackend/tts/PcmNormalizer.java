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

    /**
     * 用户音量增益（管理页 tts.gainPercent，100 = 不变，上限 400）：把已归一化的 PCM16LE 按百分比线性放大，
     * 超出范围钳到 short 上下限（硬削波）。奇数尾字节原样保留。
     */
    static byte[] applyGain16le(byte[] pcm, int gainPercent) {
        if (pcm == null || pcm.length < 2 || gainPercent == 100) {
            return pcm;
        }
        double g = gain(gainPercent);
        int n = pcm.length / 2;
        byte[] out = new byte[pcm.length];
        for (int i = 0; i < n; i++) {
            short v = (short) ((pcm[2 * i] & 0xFF) | (pcm[2 * i + 1] << 8));
            int s = clamp(v * g);
            out[2 * i] = (byte) (s & 0xFF);
            out[2 * i + 1] = (byte) ((s >> 8) & 0xFF);
        }
        if (pcm.length % 2 == 1) {
            out[pcm.length - 1] = pcm[pcm.length - 1];
        }
        return out;
    }

    /** short[] 版本（synthesize32k 直出采样时用）。 */
    static short[] applyGainShorts(short[] pcm, int gainPercent) {
        if (pcm == null || gainPercent == 100) {
            return pcm;
        }
        double g = gain(gainPercent);
        short[] out = new short[pcm.length];
        for (int i = 0; i < pcm.length; i++) {
            out[i] = (short) clamp(pcm[i] * g);
        }
        return out;
    }

    /**
     * WAV 版本：只放大 {@code data} 块的 PCM 负载，RIFF 头与其它块原样保留。
     * 找不到 data 块或不是 RIFF/WAVE 时原样返回（不猜格式）。
     */
    static byte[] applyGainWav(byte[] wav, int gainPercent) {
        if (wav == null || wav.length < 12 || gainPercent == 100) {
            return wav;
        }
        if (wav[0] != 'R' || wav[1] != 'I' || wav[2] != 'F' || wav[3] != 'F'
                || wav[8] != 'W' || wav[9] != 'A' || wav[10] != 'V' || wav[11] != 'E') {
            return wav;
        }
        int pos = 12;
        while (pos + 8 <= wav.length) {
            String id = new String(wav, pos, 4, java.nio.charset.StandardCharsets.US_ASCII);
            long size = le32(wav, pos + 4) & 0xFFFFFFFFL;
            int dataStart = pos + 8;
            if ("data".equals(id)) {
                int len = (int) Math.min(size, wav.length - dataStart);
                if (len < 2) {
                    return wav;
                }
                byte[] pcm = new byte[len];
                System.arraycopy(wav, dataStart, pcm, 0, len);
                byte[] scaled = applyGain16le(pcm, gainPercent);
                byte[] out = wav.clone();
                System.arraycopy(scaled, 0, out, dataStart, len);
                return out;
            }
            pos = dataStart + (int) Math.min(size + (size & 1), wav.length);
        }
        return wav;
    }

    private static double gain(int gainPercent) {
        if (gainPercent <= 0) {
            return 1.0;
        }
        return Math.min(gainPercent, 400) / 100.0;
    }

    private static int clamp(double v) {
        long r = Math.round(v);
        if (r > 32767) {
            return 32767;
        }
        if (r < -32768) {
            return -32768;
        }
        return (int) r;
    }

    private static int le32(byte[] b, int off) {
        return (b[off] & 0xFF) | ((b[off + 1] & 0xFF) << 8)
                | ((b[off + 2] & 0xFF) << 16) | ((b[off + 3] & 0xFF) << 24);
    }
}
