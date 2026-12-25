# 给两条并行线的边界提醒（2026-11-15）

> **2026-12-25 现状**：25503 人格已进程内化（LocalPersonaClient）、8880 TTS 外部桥与 provider=http 回退已退役；本文是当时并行期的历史边界记录。

> 两条线同时在改：**25503（Node，人格/大脑）** 和 **TTS（Java `tts` 包 + 8880）**。
> 我在改第三条线：**arcade 卡带状态机（`arcade/` 包）**。
> 本文只写"会互相踩到"的地方和"改了会静默坏"的地方。**动手前先扫一遍。**

---

## 0 · 三个人各自的地盘（不要越过）

| 线 | 可以改 | 不要碰 |
|---|---|---|
| **25503**（Node） | `NoriOSNew/Cleaned_Space_Current/01_runtime/persona/**` | 所有 `.java`、`frontend/**` |
| **TTS**（Java） | `speech/**`、`tts/**`、`config` 的 `tts` 段 | `arcade/**`、`game/**`、`persona/**` |
| **我**（arcade） | `arcade/**`、`gateway/GatewayWebSocketConfig`、`tools/arcade_probe.py` | `speech/**`、`tts/**`、25503 目录 |

**三方都不要动**：`GameDriverService.java`（它的线程/时序约束是踩了很多坑才定下来的，
6729→ 现在这版每一处注释都对应一次真实事故）、`SessionRuntime.observeUpstreamFrame`（剧情唯一入口）。

---

## 1 · TTS 线：五件必须先知道的事

### 1.1 ★ 并发闸门有两个，去掉 8880 就变成"少了一道"

```
Java NoriTtsProxyController: Semaphore(tts.parallel = 3)
        ↓
8880 server.py:             concurrency = 2
        ↓
Inworld
```

现在是**双重限流**（实际并发 = min(3,2) = **2**）。

如果 Java 直连 Inworld、8880 下线，`tts.parallel=3` 就变成唯一闸门
⇒ **实际并发从 2 变成 3**，这是行为变化，不是等价替换。

要么把 `tts.parallel` 改成 2（保守，对齐现状），
要么明确"我们有意放宽到 3"并观察 Inworld 的 rate limit。
**别默默变成 3** —— 出问题时它表现为"偶发 429/502"，很难想到是闸门少了。

### 1.2 ★ `SpeechQueue` 有线程守卫，`/nori-tts` 不在它的线程上

```java
// speech/SpeechQueue.java:60
private final ThreadGuard guard = new ThreadGuard("SpeechQueue");
// 越界访问直接抛：
// IllegalStateException: SpeechQueue 只能由属主线程 [nori-loop-main] 访问，
//                        当前线程是 [reactor-http-epoll-4]
```

这条**真实发生过**：一次改动把 `onSpoken.accept()` 从 `loop.run{}` 里挪出去，
跑到了 reactor 线程 ⇒ 异常冒到 subscribe 的 error 分支 ⇒ **那一回合一条指令都没发** ⇒
她永久不动、只能 F5，而日志里只有一行 `大脑失败`。

⇒ **TTS 改动只要不碰 `SpeechQueue`，就不会踩这个。**
需要"合成完通知谁"时，走 `loop.run(() -> ...)`，不要在 `/nori-tts` 的响应链里直接调。

### 1.3 响应头不能丢

前端 `nori-game-voice.js` 依赖这两个头来决定要不要重采样：

```
x-nori-encoding: pcm
x-nori-sample-rate: 32000
```

Java 侧这份采样率就是 `ArcadeFrame.OUT_RATE`。**丢了这个头 ⇒ 前端按 48k 播 32k 数据 ⇒ 音调不对**，
而且听起来像"供应商音色变了"，极难定位。

### 1.4 流式：HTTP 头一旦发出，就不能再回 4xx

`?stream=1` 的路径必须**先做完所有可能失败的事**（读 key、建连、收到第一块、拿到编码参数），
再写响应头。否则客户端会看到 200 + 半截音频，比直接 502 更难查。

### 1.5 密钥只从环境变量

`INWORLD_API_KEY` —— 这是项目铁律（用户 2026-10-04 立的）：
只从 env 读、缺了显式报错、**绝不写进任何提交物**、`/health` 不回显。
`Basic <key>` 里的 key 本身就是 base64 凭据，**不要再 base64 一次**。

---

## 2 · 25503 线：五件必须先知道的事

### 2.1 ★ 你看到的 92,108 B 已经过时了

它评估时读到的部署版是 `92,108 B / 1,395 行`（PERSONA 读 V4.4、不认 `transient`）。

**2026-11-15 06:15 已合并为 `100,935 B / 1,498 行`**：
- `PERSONA` 改为 `prompts/public/personality_prompt.md`（14,057 字符，无 V4.4 fallback）
- `/nori-scriptline` 已支持 `transient` / `memory` / `importance`（旧版完全不认）
- 标准记忆改为一份恒定底座 `standard_memory.md`

所以它推荐的"先做 A（补 scriptline 契约）"**已经落地**，下一刀是 **B（超时打架）**。

### 2.2 `/game-turn` 的 `actions` 必须是请求 `legal` 里的 id

```java
// GameTurnReply.parse 之后，GameDriverService 会按 legal 的 id 过滤
// 过滤成空 ⇒ 兜底取 legal[0] ⇒ 看起来"她只会一种走法"
```

返回一个 legal 里没有的 id **不会报错**，只会静默失效。

### 2.3 `transient` 的语义刚修好，别弄丢

```
transient:true → 不写 working、不建记忆卡（只上屏）
transient:false → 写 working 末 6 条、建卡
```

旧版无视这个字段、且 `importance` 硬编码 0.9 ⇒ 58 条记忆里 **45 条是重复的摸头卡**
（这条现象还在 state 里，需要清数据）。

### 2.4 `clueMode` 是已知缺口（Java 侧注释写错了）

```java
// GameTurnRequest.java:49
/** {@code clueMode} 恒发（服务端会读） */
```

**25503 里 `grep -c clueMode` = 0** —— 它根本不读。
现在靠 prompt 措辞（"如果局面里提到轮到你出提示词"）碰运气
⇒ 我画你猜给提示词会**偶发失效**，而 `PictionaryPosition` 硬等 `clue.word` ⇒ 那一手白走。

修法：`gameTurn` 里读 `body.clueMode`，为 true 时加硬约束。

### 2.5 改完必须重启，`/reload` 不生效

`PERSONA` 只在**启动时读一次**。改完不重启 = 什么都没变，**而日志里看不出区别**
（还是老的那行 `persona loaded`）。

验收用：`python3 tools/persona_contract_check.py 25503 --llm`

---

## 3 · 三方共用的文件（改之前先说一声）

| 文件 | 谁会改 | 冲突表现 |
|---|---|---|
| `config/nori-backend.json` | TTS（加 `tts` 段）/ 我（测试用端口） | 互相覆盖成对方的旧版本 |
| `tools/start-all.sh` | 已归档（2026-12-25 node 清理，见 `backups/node-era-cleanup-20261225/`）；启动改走 IDEA | — |
| `docs/ARCHITECTURE.md` | TTS（改链路图）/ 我（改弧线） | 不冲突但容易改重复 |
| `src/main/java/.../gateway/HttpReverseProxy.java` | 我（`/api/arcade/*` 放行） | TTS 若在这里加路由会冲突 |

**改 `config/nori-backend.json` 前先 `git pull`/看 `git status`**，这个文件小、改起来快、覆盖起来也无感。

---

## 4 · 我这边正在做什么（避免重复劳动）

| 事 | 状态 |
|---|---|
| cakeduel 状态机（`CakeduelEngine`，1339 行） | ✅ 已跑通，能打完一整局 |
| chess / pictionary 状态机 | 🚧 两个 agent 并行写 |
| codenames 状态机 | ⏸ **故意不写**：golden 里零条命令记录，写了就是瞎猜 |
| 四个卡带的 mount state | ✅ 已照 golden 补成真实形状（空对象会炸前端，cakeduel 踩过） |
| `tools/arcade_probe.py` 断言 | ✅ 已改成按卡带分别断言（之前对 chess/pictionary 报假失败） |

运行验证（不需要浏览器）：

```sh
/usr/bin/python3 tools/arcade_probe.py 4185 cakeduel --play   # 打完一局
/usr/bin/python3 tools/arcade_probe.py 4185 cakeduel --boot   # 验剧情（她说话）
```

---

## 5 · 一句话总结

**TTS 线**：并发闸门会从 2 变 3、别碰 `SpeechQueue`、响应头别丢、密钥只从 env。
**25503 线**：你看到的版本已过时、`actions` 必须 ⊆ `legal`、改完必须重启。
**共同**：`GameDriverService` 和 `SessionRuntime.observeUpstreamFrame` 谁都不许动。
