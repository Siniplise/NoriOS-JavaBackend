package net.siniplise.noriosbackend.persona;

import java.nio.file.Path;
import net.siniplise.noriosbackend.config.ConfigLoader;
import net.siniplise.noriosbackend.persona.llm.LlmClient;
import net.siniplise.noriosbackend.persona.state.PersonaStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 人格服务的共享装配。
 *
 * <h2>为什么必须有这一层</h2>
 * 端点一共有三处（{@code PersonaChatController}、{@code PersonaStateController}、
 * {@code PersonaGameController}）外加 {@link PersonaService}，各自一开始都是
 * 「容器里没有就自己 new 一个 {@link PersonaStore}」。问题是一个 {@code PersonaStore}
 * 就是一份内存态 + 一个整份覆盖的写盘器：四个实例指向同一个
 * {@code nori_llm_state.json} 时，A 端点写的卡 B 端点看不见，最后落盘的还可能是最旧的树。
 *
 * <p>所以在容器里出<b>唯一</b>一个 {@code PersonaStore}（与唯一一个 {@code LlmClient}），
 * 其余组件用 {@code ObjectProvider} 取它，取不到才退回自建（保持单测与"没配目录"的场景可用）。
 *
 * <h2>personaDir 没配时为什么返回 null</h2>
 * fresh 机器上 {@code paths.personaDir} 是空的——这时整个人格服务本来就不该工作
 * （{@link PersonaService} 会明确回「未配置」，而不是伪造人格）。返回 {@code null}
 * 让 bean 以 NullBean 形式存在，{@code ObjectProvider.getIfAvailable()} 拿到 {@code null}，
 * 各端点照旧走「没有共享实例」的分支并 warn，不会把启动打挂。
 */
@Configuration
public class PersonaConfig {

    private static final Logger log = LoggerFactory.getLogger(PersonaConfig.class);

    /** 与 {@code n_llm.js} 同名，迁移期直接读线上那份。 */
    static final String STATE_FILE_NAME = "nori_llm_state.json";

    @Bean
    @ConditionalOnMissingBean(PersonaStore.class)
    public PersonaStore personaStore(ObjectProvider<ConfigLoader.Loaded> configProvider) {
        ConfigLoader.Loaded loaded = configProvider.getIfAvailable(ConfigLoader::load);
        String dir = loaded == null ? null : loaded.config().paths().personaDir();
        if (dir == null || dir.isBlank()) {
            log.warn("persona: 未配置 paths.personaDir（或 NORI_PERSONA_DIR）—— "
                    + "人格状态会新建空档（记忆/关系值/台词全部从零开始），且各端点自建 store 会互相覆盖。"
                    + " 要接上真实存档，设 NORI_PERSONA_DIR 指向含 nori_llm_state.json 的目录");
            return null;
        }
        // 账户=世界 重设计：人格状态按账户存放在 data/accounts/<uuid>/persona/state.json，
        // 进程启动时还没有登录过任何人，所以这里只出「未绑定」的共享 store，
        // 登录/切换账号由 PersonaService.switchAccount 绑到对应账户文件（不再读全局 nori_llm_state.json）。
        PersonaStore store = new PersonaStore();
        log.info("persona: 共享 PersonaStore（未绑定账户，登录后按账户绑定）");
        return store;
    }

    @Bean
    @ConditionalOnMissingBean(LlmClient.class)
    public LlmClient personaLlmClient(ObjectProvider<ConfigLoader.Loaded> configProvider) {
        ConfigLoader.Loaded loaded = configProvider.getIfAvailable(ConfigLoader::load);
        if (loaded == null) {
            return null;
        }
        LlmClient client = new LlmClient(loaded);
        log.info("persona: 共享 LlmClient endpoint={} model={} configured={}",
                loaded.config().llm().baseUrl(), loaded.config().llm().model(), client.configured());
        return client;
    }
}
