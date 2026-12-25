package net.siniplise.noriosbackend.gateway;

import java.util.Map;
import net.siniplise.noriosbackend.arcade.ArcadeMode;
import net.siniplise.noriosbackend.arcade.LocalArcadeWebSocket;
import net.siniplise.noriosbackend.arcade.cartridge.CartridgeRegistry;
import net.siniplise.noriosbackend.contract.NoriPaths;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.web.reactive.HandlerMapping;
import org.springframework.web.reactive.handler.SimpleUrlHandlerMapping;
import org.springframework.web.reactive.socket.WebSocketHandler;
import org.springframework.web.reactive.socket.server.support.WebSocketHandlerAdapter;

/**
 * 把两条 WS 通道挂到具体实现上。
 *
 * <p>order 给 {@link Ordered#HIGHEST_PRECEDENCE}：WS 升级必须**先于**注解控制器与 HTTP 反代被认领，
 * 否则会被当成普通 GET 转给上游（症状是浏览器报 "Unexpected response code: 200"）。
 *
 * <h2>两种模式（{@code -Dnori.arcade.local}）</h2>
 * <ul>
 *   <li><b>off（默认）</b>：挂 {@link ArcadeWebSocketProxy}，原样转发给上游 exe。</li>
 *   <li><b>on</b>：挂 {@link LocalArcadeWebSocket}，我们自己应答，不碰上游。</li>
 * </ul>
 * 默认关是为了能**一条参数回滚**。这几天反复的教训：任何"接管"都要留秒级可逆的开关。
 */
@Configuration
public class GatewayWebSocketConfig {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(GatewayWebSocketConfig.class);

    @Bean
    public HandlerMapping arcadeWebSocketMapping(
            ObjectProvider<ArcadeWebSocketProxy> proxyProvider,
            ObjectProvider<ArcadeMode> modeProvider,
            ObjectProvider<CartridgeRegistry> registryProvider,
            ObjectProvider<net.siniplise.noriosbackend.app.SessionRuntime> sessionProvider,
            ObjectProvider<net.siniplise.noriosbackend.config.ConfigLoader.Loaded> configProvider,
            ObjectProvider<net.siniplise.noriosbackend.arcade.turn.TurnPlannerRegistry> plannerProvider,
            ObjectProvider<net.siniplise.noriosbackend.content.WorldPack> packProvider,
            ObjectProvider<net.siniplise.noriosbackend.persona.PersonaService> personaProvider,
            ObjectProvider<MediaHub> mediaProvider) {

        ArcadeMode mode = modeProvider.getIfAvailable();
        Map<String, WebSocketHandler> routes;

        if (mode != null && mode.isLocal()) {
            // 本地模式：主通道自己应答；媒体通道接受连接但不推服务端音频（还没实现）
            //
            // ★ 必须把 SessionRuntime 传进去（2026-11-15 接线）：
            //   剧情钩子 client.emitFact、我画你猜的笔画、读信补偿全在
            //   observeUpstreamFrame 里。转发模式下由 ArcadeWebSocketProxy 调，
            //   本地模式下不传就**没人接** ⇒ 冷开场不播、/nori-line 永远空
            //   ⇒ 观感是"Nori 一句话都不说"，且日志里没有任何错误。
            CartridgeRegistry registry = registryProvider.getObject();
            // 战报点评：有配置就接 LlmClient；没有配置（或没配 key）时 GameCommentator 自己
            // configured()==false，不会发请求，也不会在日志里刷错误。
            var loaded = configProvider.getIfAvailable();
            net.siniplise.noriosbackend.persona.llm.LlmClient llm =
                    loaded == null ? null : new net.siniplise.noriosbackend.persona.llm.LlmClient(loaded);
            net.siniplise.noriosbackend.arcade.report.GameCommentator commentator =
                    llm == null ? null
                            : new net.siniplise.noriosbackend.arcade.report.GameCommentator(llm);
            // 她自己走子的脑子：planner 按卡带翻译局面，LlmClient 负责问她。
            // 没有 planner 注册表或没有 LLM 配置时给 null —— LocalArcadeWebSocket 在
            // agentMode=llm 且 brain==null 时会抛 ArcadeAgentException（不静默降级）。
            net.siniplise.noriosbackend.arcade.turn.TurnPlannerRegistry planners = plannerProvider.getIfAvailable();
            net.siniplise.noriosbackend.arcade.ArcadeAgentBrain brain =
                    planners == null || llm == null
                            ? null
                            : new net.siniplise.noriosbackend.arcade.turn.LocalGameBrain(planners, llm);
            // 她的回合放到**单线程**上跑：LLM 一次要几秒，不能占着 WS 的 receive 线程
            // （占了就会让同一条连接上后续的 dispatch_ack 迟迟发不出去）。
            java.util.concurrent.ExecutorService agentPool =
                    java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
                        Thread t = new Thread(r, "nori-arcade-agent");
                        t.setDaemon(true);
                        return t;
                    });
            LocalArcadeWebSocket local = new LocalArcadeWebSocket(
                    registry, sessionProvider.getIfAvailable(), brain,
                    LocalArcadeWebSocket.agentModeFromEnv(), commentator, agentPool::execute);
            // 账号切换/登出时，把 arcade 侧的事实投影重置成该账号的（读档/新局）。
            net.siniplise.noriosbackend.app.SessionRuntime observer = sessionProvider.getIfAvailable();
            if (observer != null) {
                observer.attachArcadeReset(local::resetFacts);
            }
            // 聊天回复：本地模式下 chat 卡带的 playerMessage 交给人格层 LLM。
            // 没有 PersonaService（纯转发模式/测试）时不接，聊天卡带保持只存状态。
            net.siniplise.noriosbackend.persona.PersonaService persona = personaProvider.getIfAvailable();
            if (persona != null) {
                local.setChatReply(text -> personaReply(persona, text));
            }
            // 工件通道：把世界包里的原始工件交给本地运行时（邮件/文件/浏览器页...）。
            // 没有世界包也照常挂载：请求会回 `ok:true, artifacts:[]`，不会卡住前端。
            net.siniplise.noriosbackend.content.WorldPack pack = packProvider.getIfAvailable();
            if (pack != null && pack.loaded()) {
                local.attachArtifacts(pack);
                log.info("arcade: 工件通道已装载（{} 类）", pack.artifactsByType().keySet());
            } else {
                log.warn("arcade: 没有可用的世界包，工件通道将只回空列表");
            }
            // 芯片通道：补丁表在人格目录里（`<personaDir>/chip.json`）。读到什么算什么 ——
            // 没配人格目录、没这个文件、JSON 坏了都退回空表，扫描一律不接管（前端自己降级）。
            if (loaded != null) {
                String personaDir = loaded.config().paths().personaDir();
                net.siniplise.noriosbackend.arcade.ChipCatalog chips =
                        personaDir == null || personaDir.isBlank()
                                ? net.siniplise.noriosbackend.arcade.ChipCatalog.empty()
                                : net.siniplise.noriosbackend.arcade.ChipCatalog.load(
                                        java.nio.file.Path.of(personaDir).resolve("chip.json"));
                local.attachChips(chips);
            } else {
                log.warn("arcade: 没有配置可读，芯片通道不接管任何扫描");
            }
            // 画布缓存：玩家笔画不进 state（服务端只回 ack），单独攒一份给她的猜词回合看。
            // WS 与 brain 共享同一个实例 —— 观察与读取必须是同一份。
            net.siniplise.noriosbackend.arcade.turn.PaintingCache paintings =
                    new net.siniplise.noriosbackend.arcade.turn.PaintingCache();
            local.attachPaintings(paintings);
            // 媒体通道要真的把 PCM 帧推给前端（聊天回复/台词的 TTS 都走这里），
            // 所以本地媒体 WS 必须注册进 MediaHub —— 以前它是空壳，TTS 合成了也没人收。
            MediaHub mediaHub = mediaProvider.getIfAvailable();
            routes = Map.of(
                    NoriPaths.WS_MAIN, local,
                    NoriPaths.WS_MEDIA, new LocalArcadeWebSocket.Media(mediaHub));
        } else {
            ArcadeWebSocketProxy proxy = proxyProvider.getObject();
            routes = Map.of(
                    NoriPaths.WS_MAIN, proxy,
                    NoriPaths.WS_MEDIA, proxy);
        }

        SimpleUrlHandlerMapping mapping = new SimpleUrlHandlerMapping();
        mapping.setOrder(Ordered.HIGHEST_PRECEDENCE);
        mapping.setUrlMap(routes);
        return mapping;
    }

    /**
     * 用**自定义**的握手服务替换默认实现。
     *
     * <p>默认的 {@code new WebSocketHandlerAdapter()} 不会回选子协议，浏览器会因此直接关闭连接
     * （详见 {@link SubProtocolHandshakeService} 的类注释）。
     * 本地模式同样需要它 —— 客户端照样请求 `arcade.v1, ticket.<票>`。
     */
    @Bean
    public WebSocketHandlerAdapter webSocketHandlerAdapter() {
        return new WebSocketHandlerAdapter(new SubProtocolHandshakeService());
    }
    /** 把一条玩家消息交给人格层，取她这一轮的纯文本回复和情绪。 */
    private static LocalArcadeWebSocket.ChatReply personaReply(
            net.siniplise.noriosbackend.persona.PersonaService persona, String text) {
        var body = tools.jackson.databind.json.JsonMapper.builder().build().createObjectNode();
        body.put("model", "nori");
        body.putArray("messages").addObject().put("role", "user").put("content", text);
        net.siniplise.noriosbackend.persona.PersonaService.ChatReply reply = persona.chat(body);
        return reply == null
                ? new LocalArcadeWebSocket.ChatReply("", "neutral")
                : new LocalArcadeWebSocket.ChatReply(reply.text(), reply.emotion());
    }
}
