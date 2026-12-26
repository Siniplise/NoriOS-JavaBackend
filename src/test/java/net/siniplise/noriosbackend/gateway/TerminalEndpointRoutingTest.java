package net.siniplise.noriosbackend.gateway;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/** 网关放行名单：游戏内终端配置接口不能掉进静态/SPA 兜底。 */
class TerminalEndpointRoutingTest {

    @Test
    void terminalConfigIsOwnEndpoint() {
        assertTrue(HttpReverseProxy.isOwnEndpoint("/api/terminal/config"));
    }

    @Test
    void unrelatedApiPathStillFallsThrough() {
        assertFalse(HttpReverseProxy.isOwnEndpoint("/api/not-a-real-endpoint"));
    }
}
