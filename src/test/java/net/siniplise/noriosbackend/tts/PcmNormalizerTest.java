package net.siniplise.noriosbackend.tts;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Random;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("PcmNormalizer：语音响度归一化")
class PcmNormalizerTest {

    private static byte[] pcm(short[] samples) {
        ByteBuffer b = ByteBuffer.allocate(samples.length * 2).order(ByteOrder.LITTLE_ENDIAN);
        for (short s : samples) {
            b.putShort(s);
        }
        return b.array();
    }

    private static double rmsOf(byte[] pcm) {
        int n = pcm.length / 2;
        double sum = 0;
        for (int i = 0; i < n; i++) {
            short v = (short) ((pcm[2 * i] & 0xFF) | (pcm[2 * i + 1] << 8));
            sum += (double) v * v;
        }
        return Math.sqrt(sum / n) / 32768.0;
    }

    private static int peakOf(byte[] pcm) {
        int peak = 0;
        for (int i = 0; i < pcm.length / 2; i++) {
            short v = (short) ((pcm[2 * i] & 0xFF) | (pcm[2 * i + 1] << 8));
            peak = Math.max(peak, Math.abs((int) v));
        }
        return peak;
    }

    @Test
    @DisplayName("Inworld 实测电平（RMS≈-25dBFS、峰值 0.27）被抬到约 -16dBFS 目标")
    void liftsQuietInworldLikeAudioToTarget() {
        short[] s = new short[32000];
        // 模拟实测：RMS ≈ 0.055、峰值 ≈ 0.27（语音波峰因数 ≈ 5：正弦体 + 一个尖峰）
        for (int i = 0; i < s.length; i++) {
            s[i] = (short) Math.round((Math.sin(i * 0.05) * 0.078) * 32767);
        }
        s[0] = (short) Math.round(0.27 * 32767);
        byte[] before = pcm(s);
        double beforeRms = rmsOf(before);
        byte[] after = PcmNormalizer.normalize16le(before);
        double afterRms = rmsOf(after);
        assertThat(beforeRms).isLessThan(0.08);
        assertThat(afterRms).isBetween(PcmNormalizer.TARGET_RMS * 0.9, PcmNormalizer.TARGET_RMS * 1.1);
        assertThat(peakOf(after)).isLessThanOrEqualTo((int) Math.ceil(0.98 * 32768));
    }

    @Test
    @DisplayName("已经很响的音频不放大、不削波")
    void doesNotAmplifyAlreadyLoudAudio() {
        short[] s = new short[1000];
        for (int i = 0; i < s.length; i++) {
            s[i] = (short) (i % 2 == 0 ? 30000 : -30000);
        }
        byte[] before = pcm(s);
        byte[] after = PcmNormalizer.normalize16le(before);
        assertThat(after).isEqualTo(before);
    }

    @Test
    @DisplayName("静音保持静音")
    void silenceStaysSilence() {
        byte[] before = pcm(new short[800]);
        byte[] after = PcmNormalizer.normalize16le(before);
        assertThat(after).isEqualTo(before);
    }

    @Test
    @DisplayName("峰值保护：增益后峰值不超过 0.98 满幅")
    void peakIsCeilingGuarded() {
        // RMS 低但峰值不小的波形（1 个尖峰 + 静音）：增益会被峰值上限压住
        short[] s = new short[8000];
        s[0] = 30000;
        byte[] before = pcm(s);
        byte[] after = PcmNormalizer.normalize16le(before);
        assertThat(peakOf(after)).isLessThanOrEqualTo((int) Math.ceil(0.98 * 32768));
    }
}
