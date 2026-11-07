package net.siniplise.noriosbackend.speech;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * {@code /nori-tts} 的 stream 判据。
 *
 * <p>这条判据决定了走"整段 WAV"还是"裸 PCM 分块"。走错的后果很具体：
 * WAV 要等整段合成完才有第一个字节（实测首字节 ≈ 收完耗时），
 * 首声响会被拖到 1.5 秒以上。所以判据必须和 Node 版**逐字一致**：只认 {@code stream=1}。
 */
class NoriTtsStreamParamTest {

    @Test
    @DisplayName("只有 stream=1 才算流式（与 Node 版同一个判据）")
    void onlyStreamOne() {
        assertThat(NoriTtsProxyController.hasStreamParam("stream=1")).isTrue();
        assertThat(NoriTtsProxyController.hasStreamParam("a=1&stream=1")).isTrue();
        assertThat(NoriTtsProxyController.hasStreamParam("stream=1&b=2")).isTrue();
    }

    @Test
    @DisplayName("其它写法一律走整段 WAV：stream=0 / stream=true / stream（无值）")
    void othersAreNotStream() {
        assertThat(NoriTtsProxyController.hasStreamParam("stream=0")).isFalse();
        assertThat(NoriTtsProxyController.hasStreamParam("stream=true")).isFalse();
        assertThat(NoriTtsProxyController.hasStreamParam("stream")).isFalse();
        assertThat(NoriTtsProxyController.hasStreamParam("xstream=1")).isFalse();
    }

    @Test
    @DisplayName("没有 query 也不炸")
    void noQuery() {
        assertThat(NoriTtsProxyController.hasStreamParam((String) null)).isFalse();
        assertThat(NoriTtsProxyController.hasStreamParam("")).isFalse();
    }
}
