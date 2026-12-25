# TTS · Java 直连 Inworld（去 8880 Python 桥）

> **2026-12-25 现状**：`provider=http` 回退与 `tts/HttpTtsClient` 已退役（8880 外部桥、`upstreams.tts`、`tts.bridgeBaseUrl` 全删，管理页不再有 provider 选项）；TTS 只走 Java 直连 Inworld。下文关于 http 回退的内容是当时的记录。
>
> 状态：**2026-11-15 06:3x 已实现并冒烟通过**。基线 `ee45eb9` 起（那条提交被并行线顺手带上了
> 本线的前半部分代码，本文记录**最终设计**与剩余事项）。
>
> **2026-11-22 收敛**：删掉平行的 `speech/SpeechService`（结论与证据见 §8），
> 补上 F1/F3/F5 的单测（`TtsConfigTest`、`NoriTtsHealthTest`、`InworldTtsClientTest` 新增两例）。
>
> 一句话：`Java → 8880 Python(aiohttp + inworld-tts SDK) → api.inworld.ai`
> 变成 `Java → api.inworld.ai`。少一个进程、少一份 Python 运行时依赖。

---

## 1 · 链路与文件

```
浏览器 / 台词队列
   │
   ├─ 内部台词（SpeechQueue → SessionRuntime.speakLines → TtsClient）── 要 PCM@32k（直接切帧，无解码/重采样）
   │
   └─ /nori-tts（前端 shim）── 默认 WAV@48k；?stream=1 裸 PCM@32k
          │
          ▼
   tts/InworldTtsClient  ── 直连 https://api.inworld.ai
          ├─ POST /tts/v1/voice        整段（JSON {"audioContent": base64}）
          └─ POST /tts/v1/voice:stream NDJSON，每行 result.audioContent
```

| 文件 | 职责 |
|---|---|
| `tts/InworldTtsClient.java` | REST 客户端 + 响应解析 + **唯一并发闸门** + 请求体构造 |
| `tts/WavPatcher.java` | 回填流式 WAV 的 RIFF/data 长度（Inworld 用 `0xFFFFFFFF` 占位） |
| `tts/TtsException.java` | 统一显式错误（带状态码/上游原话） |
| `config/TtsConfig.java` | provider 选择（`@Primary TtsClient`）：inworld / http |
| `speech/NoriTtsProxyController.java` | `/nori-tts`（inworld 时本地合成；http 时旧转发）、`GET /nori-tts/health` |
| `tts/HttpTtsClient.java` | **回退路径**：provider=http 时继续走外部桥（8880） |

---

## 2 · 配置（`config` 的 `tts` 段）

| 键 | 默认 | 说明 |
|---|---|---|
| `provider` | `inworld` | `inworld`=Java 直连；`http`=旧外部桥（秒级回退） |
| `inworldBaseUrl` | `https://api.inworld.ai` | |
| `model` | `inworld-tts-2` | |
| `voice` | `Xinyi` | 旧克隆音色已失效；候选 Xinyi/Mei/Xiaoyin/Jing |
| `language` | `zh-CN` | |
| `deliveryMode` | `STABLE` | Nori 只用 STABLE（BALANCED/CREATIVE 太情绪化） |
| `speakingRate` | `0.95` | 已调好，别动 |
| `temperature` | `0.9` | 已调好，别动 |
| `timeoutMs` | `20000` | 单次合成上限 |
| `parallel` | **`2`** | 见 §3；旧实际并发 = min(Java 3, Python 2) = 2 |
| `voice`/`gapMs`/`prefetch` | — | 原有行为不变 |

环境变量覆盖：`NORI_TTS_PROVIDER` / `NORI_INWORLD_BASE_URL` / `NORI_INWORLD_MODEL` /
`NORI_INWORLD_LANGUAGE` / `NORI_INWORLD_DELIVERY_MODE` / `NORI_INWORLD_SPEAKING_RATE` /
`NORI_INWORLD_TEMPERATURE` / `NORI_TTS_TIMEOUT_MS` / `NORI_TTS_PARALLEL`。

**密钥**：`secrets.inworldKeyEnv`（默认 `INWORLD_API_KEY`）指向的环境变量，只从 env 读；
缺失时**显式报错**（`TtsException`），不静默降级；`/nori-tts/health` 只报
`keyConfigured: true/false`，**绝不回显值**。鉴权头是 `Authorization: Basic <INWORLD_API_KEY>`
（key 本身就是 base64 凭据，不要再编码一次）。

---

## 3 · 并发：去掉 8880 后闸门从"两道"变"一道"

旧链路：`NoriTtsProxyController Semaphore(tts.parallel=3)` → `8880 concurrency=2`
⇒ 实际并发 = min(3,2) = **2**。

现在 8880 下线，如果只留接口层的 3，就会**静默放宽到 3**（表现为偶发 429/502，很难归因）。
处理（按 `PARALLEL_LANES.md` §1.1 的保守选项）：

1. 默认配置 `tts.parallel` 从 3 改为 **2**（等效替换）；
2. `InworldTtsClient` 内置 **Semaphore(tts.parallel)**：内部台词队列与 `/nori-tts`
   **共用同一个闸门**（旧 Python 的 concurrency 就是全局的）；
3. 想放宽到 3+：显式改 `tts.parallel`，并观察 Inworld 的 429/延迟。

> 注意：`SessionRuntime.enqueueLine` 的预取会并发起多个 `synthesize32k`；闸门在 client 里，
> 所以并发上限对"内部 + 端点"合并生效。

---

## 4 · 流式：顺序与响应头

- `?stream=1` 必须**先拿到第一块，再写响应头**（`switchOnFirst`）：
  上游 401/429/超时在写头之前 ⇒ 回 **502 JSON**；一旦开始吐 ⇒ 只能截断 + 日志。
  否则客户端看到"200 + 半截音频"，比直接 502 难查。
- 响应头（前端 shim 依赖，丢了会按 48k 播 32k ⇒ 音调不对）：
  `x-nori-encoding: pcm`、`x-nori-sample-rate: 32000`（= `ArcadeFrame.OUT_RATE`）。
- 整段 WAV 端点请求 `WAV@48k`，返回前用 `WavPatcher` 回填 RIFF/data 长度。

## 5 · 不要碰（与并行线的边界）

- `speech/SpeechQueue.java`：有线程守卫（只能在 `nori-loop-main` 上访问）。
  TTS 改动**不碰它**；需要"合成完通知谁"走 `loop.run(() -> ...)`。
- `GameDriverService.java`、`SessionRuntime.observeUpstreamFrame`：三方共用的禁区（见 `PARALLEL_LANES.md`）。
- `arcade/**`、`game/**`、25503 目录：不属于本线。

---

## 6 · 验证

已做（2026-11-15）：

```sh
# 单测（javac + JUnit launcher；未跑 gradle）
# TTS 线 + 配置 + Spring 装配：48/48
```

| 用例 | 结果 |
|---|---|
| 请求体形状/鉴权（假上游） | ✅ `audioEncoding=PCM, sampleRateHertz=32000`、`Basic test-key` |
| WAV 长度回填 | ✅ RIFF/data 与真实长度一致 |
| NDJSON 流式（坏行/空行/半行） | ✅ |
| 并发闸门 | ✅ 4 个并发请求，上游同时在飞 ≤ 2 |
| 密钥缺失/5xx/空 audioContent | ✅ 显式 `TtsException` |
| Spring 装配（HttpProxyTest 起全上下文） | ✅ |

**真链路冒烟**（真 key、真 `api.inworld.ai`，一句 `你好呀，我是 Nori。`）：

```
PCM@32k samples=60303  tookMs=7309（冷连接）  estAudioMs=1884
WAV bytes=189114       tookMs=1852（热连接）  riffSize/dataSize 回填正确
```

## 7 · 还差什么（下一步）

1. **真机验证**：IDEA 重启（新代码 + 继承 `INWORLD_API_KEY`）→ 开游戏听台词；
   `curl localhost:4183/nori-tts/health` 应返回 `provider=inworld`、`keyConfigured=true`。
2. 真机确认后：`tools/start-all.sh` 去掉 8880 启动（2026-12-25 已随 node 时代清理归档）、`docs/ARCHITECTURE.md` 的 TTS 箭头改直连；
   在本机停掉 8880（**先保留 `provider=http` 回退一个版本**）。
3. 前端 `nori-game-voice.js` 目前 `streamMode` 默认 `off`（全整段）；直连后首字节/总耗时数据
   再决定是否恢复流式。
4. 不在本线范围：`/game-turn` 的 `clueMode`、25503 超时打架（见 `PARALLEL_LANES.md` §2）。

---

## 8 · 遗留：SpeechService 的处置（F4）

**结论：删。** `speech/SpeechService.java` 与 `speech/SpeechServiceTest.java` 已于 2026-11-22 删除。

理由（按证据强弱排序）：

1. **生产零引用，真实路径不在它身上。**
   `SessionRuntime.java:190` 的 `speak()` 与 `SessionRuntime.java:454`/`:467` 的
   `speakLines()`/`speakOne()` 直接 `tts.synthesize32k(...) → framer.sentence(...) → sink.send(...)`。
   删之前全库（排除 `build/`、`.git/`）只有这些地方提到它：
   `SpeechServiceTest`（唯一消费者）、`docs/TTS_JAVA_DIRECT.md`（本文 §1 链路图、§3 提示，已改）、
   `docs/PORT_INVENTORY.md:34-35`（"未接线"清单）、`docs/WaitingTest.md:66/84`（F4/H2 条目）。
   生产代码 0 引用。

2. **它不是"少了一层"，而是少三样主路径必须的东西。**
   `SpeechService.framesFor` 只做「合成 → 组帧 → 返回 `List<ArcadeFrame>`」，而真正出帧要求：
   - **回到会话线程组帧**（`SessionRuntime.java:195` 的 `onLoop`）——`SpeechFramer` 的
     `sequence/chunkId` 必须与发送顺序同源（Q5）。`framesFor` 的 `map` 跑在 reactor 线程。
   - **推给媒体通道**（`SessionRuntime.java:198-206`、`:481-487` 的 `MediaSink.send`）。
   - **预取**（`SessionRuntime.java:426-441` 的 `enqueueLine` 直接写 `ttsPrefetch`，
     `speakOne` 再取，失败 `onErrorReturn(new short[0])`）。`SpeechService` 不参与预取。

3. **平行实现已经漂移了，而且漂在"失败兜底"这种最要命的地方。**
   `SpeechService.placeholder` 用
   `UUID.nameUUIDFromBytes(("op-" + blockId).getBytes())` 现造一个 operationId，再配随机 messageId；
   主路径的 `SpeechFramer` 用的是整条连接唯一的真实 `operationId/messageId`。
   前端按 operationId 关联一次回复，两个来源就是"同一 block 两种 op id"。
   而它想做的事 `SpeechFramer` 本来就会做：`sentence(new short[0], blockId)` 产出一个 complete 空帧
   （`TtsPipelineTest.emptySentenceStillCompletes` 钉着），主路径的兜底是
   `onErrorReturn(new short[0])` + `framer.sentence(...)`，不需要第二种写法。
   另外 `placeholder` 从来没被 `SpeechServiceTest` 测过（3 例只覆盖 `framesFor`）。

4. **"接"的代价大于收益，而且会踩禁区。**
   要让它接管主路径，得把 loop 线程、`MediaSink` 推送、预取、失败兜底全搬进这个类——
   等于把一个知道 `TtsClient` 和 32k PCM 的**媒体通道层**改造成**线程/推送层**；
   而 `SessionRuntime` 在 §5 的「不要碰」清单里（三方共用）。
   `_arch/94_speech_orchestrator_plan.md` 给编排层定的铁律是「只做分段、排队、决定何时放哪句；
   不得知道供应商、音频格式、采样率、音色、合成耗时」——那层在 Java 侧是
   `SpeechQueue` + `NoriLineController` + `SessionRuntime`；`SpeechService` 恰好是"知道格式的那层"，
   不该再往上长。

5. **删掉不减少覆盖。** 原 `SpeechServiceTest` 的三条语义在 `TtsPipelineTest` 都有等价用例：
   1 秒 → 6 帧且末帧 complete（`slicesOneSentence`）、gap 拼进末帧（`gapIsAppendedIntoLastFrame`）、
   chunkId 跨句累计（`chunkIdAccumulatesAcrossSentences`）。

**后续**：`docs/PORT_INVENTORY.md:34-35` 的「未接线」清单还列着 `speech/SpeechService.java`，
需要同步删掉（该文件不在本次改动的写作用域内）。

## 9 · 遗留问题的验收（F1 / F3 / F5）

| 项 | 场景 | 测试 |
|---|---|---|
| F1 | `provider=http` 时 `@Primary TtsClient` 选出 `HttpTtsClient`；且它真的按 `upstreams.tts` 请求 `/tts`（WAV@48k → PCM@32k） | `TtsConfigTest`（4 例，含大小写与缺省走 inworld 的反向断言） |
| F3 | 同时排 3 句，上游同时在飞**恰好** 2 条（=3 说明闸门失效，=1 说明被意外串行化），且 3 句都真的完成合成 | `InworldTtsClientTest.threeQueuedLinesKeepExactlyTwoInFlight`（另有 4 并发 ≤2 的上限回归） |
| F5 | 缺 key 时 `synthesize32k` / `wav48kBytes` / `streamPcm32k` 三条路都抛 `TtsException` 并点名 `INWORLD_API_KEY` | `InworldTtsClientTest.missingKeyFailsExplicitly` + `missingKeyFailsOnEveryPath` |
| F5 | `GET /nori-tts/health` 只报 `keyConfigured: true/false`，响应体不含 key；`provider=http` 时报 `bridge`、不报 key 状态 | `NoriTtsHealthTest`（3 例） |

验证命令（多 agent 共用 `build/` 时必须走 flock 包装，否则会抢 test worker）：

```sh
tools/gtest.sh --offline test --tests "*tts*" --tests "*speech*"
# 2026-11-22：9 个测试类 / 49 tests / 0 failures，BUILD SUCCESSFUL
```
