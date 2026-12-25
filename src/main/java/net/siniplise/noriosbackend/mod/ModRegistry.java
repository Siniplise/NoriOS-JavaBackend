package net.siniplise.noriosbackend.mod;

import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.ServiceLoader;
import java.util.Set;
import java.util.stream.Stream;
import net.siniplise.noriosbackend.obs.logging.Critical;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * mod 注册表 + 加载器。
 *
 * <h2>怎么用</h2>
 * 把 jar 丢进 {@code mods/} 目录（相对工作目录），重启即可。
 * jar 里用标准的 {@code META-INF/services} 声明 {@link NoriMod} 的实现 ——
 * 用 {@link ServiceLoader} 而不是自定义扫描：这是 Java 原生约定，
 * mod 作者不必学我们一套私有格式。
 *
 * <h2>★ 一条铁律：加载失败绝不能影响主程序</h2>
 * 一个第三方 jar 里可能有任何东西（错版本、缺依赖、构造器抛异常、甚至签名不匹配）。
 * 这些全部必须被**就地捕获**，记进 {@link Failure} 并继续 ——
 * 用户重启后看到的是"NoriOS 正常 + 一条 mod 失败记录"，
 * 而不是"整个服务起不来、还不知道为什么"。
 *
 * <p>这类"因为一个可选组件坏掉而全站不可用"的设计，在真实系统里是最伤人的一种。
 *
 * <h2>为什么不热加载</h2>
 * 热加载要处理类卸载、状态迁移、连接重建 —— 收益远小于复杂度。
 * 重启一次只要几秒（实测 2.5~3s），而热加载的坑要几十天。
 * 现在明确不做，需要时再说。
 */
@Component
public class ModRegistry {

    private static final Logger log = LoggerFactory.getLogger(ModRegistry.class);

    /** mod 目录（相对工作目录）。 */
    public static final String MODS_DIR = "mods";

    private final Map<String, NoriMod> mods = new LinkedHashMap<>();
    private final Map<String, CartridgePlugin> cartridges = new LinkedHashMap<>();
    private final Map<String, TurnPolicy> turnPolicies = new LinkedHashMap<>();
    private final Map<String, Path> staticRoots = new LinkedHashMap<>();
    private final List<Failure> failures = new ArrayList<>();

    /** 加载失败的记录：给管理端和日志看，不抛。 */
    public record Failure(String source, String reason) {
    }

    public ModRegistry() {
        this(Path.of(MODS_DIR));
    }

    ModRegistry(Path modsDir) {
        load(modsDir);
    }

    private void load(Path modsDir) {
        if (!Files.isDirectory(modsDir)) {
            // 没有目录是**正常状态**（默认就没有 mod），不必吵
            log.debug("mod: 没有 {} 目录，跳过", modsDir.toAbsolutePath());
            return;
        }
        List<Path> jars;
        try (Stream<Path> s = Files.list(modsDir)) {
            jars = s.filter(p -> p.getFileName().toString().endsWith(".jar"))
                    .sorted()
                    .toList();
        } catch (IOException e) {
            log.error("mod: 扫不了 {}: {}", modsDir, e.toString());
            return;
        }
        if (jars.isEmpty()) {
            log.debug("mod: {} 里没有 jar", modsDir.toAbsolutePath());
            return;
        }
        log.debug("mod: 发现 {} 个 jar，开始加载", jars.size());

        List<NoriMod> discovered = new ArrayList<>();
        for (Path jar : jars) {
            discovered.addAll(discover(jar));
        }
        // 按 order() 排，小的先；相同则保持文件名顺序（稳定，便于复现）
        discovered.sort(Comparator.comparingInt(NoriMod::order));

        for (NoriMod mod : discovered) {
            install(mod, modsDir);
        }

        log.info("mod: 加载完成 —— {} 个 mod，{} 个卡带，{} 个判定策略{}",
                mods.size(), cartridges.size(), turnPolicies.size(),
                failures.isEmpty() ? "" : "，" + failures.size() + " 个失败（见 /api/admin/mods）");
    }

    /** 从单个 jar 里找实现；任何异常都变成一条 Failure。 */
    private List<NoriMod> discover(Path jar) {
        List<NoriMod> found = new ArrayList<>();
        try {
            // 每个 jar 独立 loader，父级是本类的 loader：mod 能看见我们的接口，看不见别的 mod
            URLClassLoader loader = new URLClassLoader(
                    new URL[]{jar.toUri().toURL()},
                    NoriMod.class.getClassLoader());
            ServiceLoader<NoriMod> sl = ServiceLoader.load(NoriMod.class, loader);
            for (NoriMod mod : sl) {
                found.add(mod);
            }
            if (found.isEmpty()) {
                failures.add(new Failure(jar.getFileName().toString(),
                        "jar 里没有 META-INF/services/" + NoriMod.class.getName() + " 声明"));
            }
        } catch (Throwable t) {
            // Throwable 而非 Exception：jar 里可能有 NoClassDefFoundError / LinkageError，
            // 那些不是 Exception，漏掉就会一路冒到启动流程把服务弄挂。
            log.error(Critical.CRITICAL, "mod: 解析 " + jar + " 失败", t);
            failures.add(new Failure(jar.getFileName().toString(), t.toString()));
        }
        return found;
    }

    /** 装一个 mod：查版本、查依赖、调 onLoad。全程不许抛。 */
    private void install(NoriMod mod, Path modsDir) {
        String id;
        try {
            id = mod.id();
        } catch (Throwable t) {
            failures.add(new Failure("(取 id 失败)", t.toString()));
            return;
        }
        if (id == null || id.isBlank()) {
            failures.add(new Failure("(空 id)", "id() 返回空"));
            return;
        }
        if (mods.containsKey(id)) {
            failures.add(new Failure(id, "id 重复，后加载的被忽略"));
            return;
        }
        String api;
        try {
            api = mod.apiVersion();
        } catch (Throwable t) {
            failures.add(new Failure(id, "读 apiVersion 失败: " + t));
            return;
        }
        if (!NoriMod.API_VERSION.equals(api)) {
            // 明确拒绝，而不是"试试看"。半兼容的 mod 在运行期造成的错极难归因。
            failures.add(new Failure(id,
                    "API 版本不匹配：mod 要求 " + api + "，本服务是 " + NoriMod.API_VERSION));
            log.warn("mod: {} 拒绝加载 —— API 版本 {} != {}", id, api, NoriMod.API_VERSION);
            return;
        }
        for (String need : safeRequires(mod, id)) {
            if (!mods.containsKey(need)) {
                failures.add(new Failure(id, "缺少依赖 mod: " + need));
                return;
            }
        }
        var ctx = new Ctx(id, modsDir.resolve(id));
        try {
            mod.onLoad(ctx);
        } catch (Throwable t) {
            log.error(Critical.CRITICAL, "mod: " + id + " 的 onLoad 抛了异常（该 mod 被跳过）", t);
            failures.add(new Failure(id, "onLoad 失败: " + t));
            // 已经注册的东西要撤掉，避免"半装的 mod"留下痕迹
            cartridges.keySet().removeIf(k -> ctx.ownedCartridges.contains(k));
            turnPolicies.keySet().removeIf(k -> ctx.ownedPolicies.contains(k));
            staticRoots.keySet().removeIf(k -> ctx.ownedStatics.contains(k));
            return;
        }
        mods.put(id, mod);
        log.info("mod: 已加载 {} v{}（{}）", id, safeVersion(mod), mod.name());
    }

    private static String safeVersion(NoriMod mod) {
        try {
            return mod.version();
        } catch (Throwable t) {
            return "?";
        }
    }

    private static List<String> safeRequires(NoriMod mod, String id) {
        try {
            return mod.requiresMods() == null ? List.of() : mod.requiresMods();
        } catch (Throwable t) {
            return List.of();
        }
    }

    // ── 查询（给驱动与管理端） ──────────────────────────────

    /** 某卡带的自定义判定策略，没有则 null（调用方回退内置）。 */
    public TurnPolicy turnPolicy(String cartridgeId) {
        return turnPolicies.get(cartridgeId);
    }

    /** 某卡带的插件实现，没有则 null（= 走内置硬编码分支）。 */
    public CartridgePlugin cartridge(String cartridgeId) {
        return cartridges.get(cartridgeId);
    }

    /** `/_mods/{id}/` → 目录。给静态托管用。 */
    public Path staticRoot(String modId) {
        return staticRoots.get(modId);
    }

    public Map<String, Path> staticRoots() {
        return Map.copyOf(staticRoots);
    }

    public List<String> loadedModIds() {
        return List.copyOf(mods.keySet());
    }

    public List<String> cartridgeIds() {
        return List.copyOf(cartridges.keySet());
    }

    public List<Failure> failures() {
        return List.copyOf(failures);
    }

    /** 管理端用的一份快照。 */
    public Map<String, Object> snapshot() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("apiVersion", NoriMod.API_VERSION);
        out.put("mods", mods.entrySet().stream()
                .map(e -> Map.of("id", e.getKey(), "version", safeVersion(e.getValue())))
                .toList());
        out.put("cartridges", cartridgeIds());
        out.put("turnPolicies", List.copyOf(turnPolicies.keySet()));
        out.put("staticRoots", staticRoots.entrySet().stream()
                .map(e -> Map.of("mod", e.getKey(), "dir", e.getValue().toString()))
                .toList());
        out.put("failures", failures.stream()
                .map(f -> Map.of("source", f.source(), "reason", f.reason()))
                .toList());
        return out;
    }

    /** 每个 mod 一个 ctx；记录它注册了哪些 key，失败时好撤销。 */
    private final class Ctx implements ModContext {
        private final String id;
        private final Path origin;
        private final Set<String> ownedCartridges = new HashSet<>();
        private final Set<String> ownedPolicies = new HashSet<>();
        private final Set<String> ownedStatics = new HashSet<>();

        Ctx(String id, Path origin) {
            this.id = id;
            this.origin = origin;
        }

        @Override
        public String modId() {
            return id;
        }

        @Override
        public Path originDir() {
            return origin;
        }

        @Override
        public boolean registerCartridge(CartridgePlugin cartridge) {
            if (cartridge == null) {
                return false;
            }
            String cid;
            try {
                cid = cartridge.cartridgeId();
            } catch (Throwable t) {
                return false;
            }
            if (cid == null || cid.isBlank() || cartridges.containsKey(cid)) {
                return false;
            }
            cartridges.put(cid, cartridge);
            ownedCartridges.add(cid);
            return true;
        }

        @Override
        public boolean registerTurnPolicy(String cartridgeId, TurnPolicy policy) {
            if (cartridgeId == null || cartridgeId.isBlank() || policy == null
                    || turnPolicies.containsKey(cartridgeId)) {
                return false;
            }
            turnPolicies.put(cartridgeId, policy);
            ownedPolicies.add(cartridgeId);
            return true;
        }

        @Override
        public void serveStaticFrom(Path dir) {
            if (dir == null) {
                return;
            }
            staticRoots.put(id, dir.toAbsolutePath().normalize());
            ownedStatics.add(id);
        }

        @Override
        public boolean hasCartridge(String cartridgeId) {
            return cartridges.containsKey(cartridgeId);
        }

        @Override
        public List<String> cartridges() {
            return List.copyOf(cartridges.keySet());
        }
    }
}
