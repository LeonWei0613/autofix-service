# 【优化】LLM token 消耗计量

## 一、需求背景

| 字段 | 值 |
|------|------|
| 需求来源 | 内部技术梳理（T4 复测后提出：成本只有耗时口径，缺 token 口径） |
| 需求背景 | 全链路调用 LLM 但从未计量 token，响应里的 `usage` 字段被直接丢弃，成本无法核算、优化无从判断 |
| 涉及服务 | autofix-service |
| 涉及数据库表 | 无（本次不落台账，见 3.3） |
| 外部依赖 | 百炼 OpenAI 兼容模式 `/chat/completions`（响应体的 `usage` 字段） |
| 负责人 | 魏中元 |
| 开发时间 | 2026-11-05 |

**问题起点**：`LlmClient.chat()` 拿到响应后只读 `choices[0].message.content`，OpenAI 兼容协议标准返回的 `usage`（`prompt_tokens` / `completion_tokens` / `total_tokens`）从未被读取。全库搜 `token` 只有两类命中，都不是计量：

- `AutoFixProperties.llm.max-input-chars = 18000` —— **字符数**预算，且只作用于诊断阶段的代码切片，不含输出、不含审查 prompt；
- 各处注释里的"省 token""有 token 成本" —— 纯定性描述，无任何数字支撑。

**一个需要澄清的前提**：本工程**没有使用任何 LLM 框架**（pom 里只有 spring-boot-starter-web、aliyun-log、sqlite-jdbc、lombok），LLM 调用是手写 `java.net.http.HttpClient` + Jackson 直连 `/chat/completions`。因此 Spring AI / LangChain4j 那类框架自带的 usage 统计与 Observation 埋点并不存在，"框架通用能力"这一预设不成立。好在协议层天然带 `usage`，取出来即可，比引框架更直接也更准（框架读的也是同一个字段）。

## 二、链路梳理

**全部 LLM 调用收敛在单一出口**，这是本次改动能一处埋点全覆盖的结构性原因：

```
AutoFixPipeline.processOne ──┐
PatchReplayService.doReplay ─┼─→ LlmClient.diagnose   ─┐
DiffChecklistGate.run ───────┼─→ LlmClient.reviewPatch ─┼─→ chat(stage, system, user) ─→ HTTP
ReviewPipeline(修订轮) ──────┼─→ LlmClient.revisePatch ─┤        ↑ 唯一埋点位置
TriggerController /test/llm ─┴─→ LlmClient.ping       ─┘
```

**一条工单不是一次调用，而是 `1 + 2N-1` 次**（诊断 1 次、N 轮审查各 1 次、N-1 轮修订各 1 次），因此计量分三层：

| 层级 | 位置 | 输出 |
|------|------|------|
| 调用级 | `LlmClient.chat()` | 每次调用一行：阶段 / model / 输入 / 输出 / 合计 / 耗时 |
| 任务级 | `TokenMeter`（ThreadLocal），边界在 `runOnce` 的 for 与 `replay` 的 try/finally | 一条工单一行汇总 + 分阶段明细 |
| 轮级 | `TokenMeter.Tally` | 整轮汇总，进日志与 `/run/now` 响应的 `llmTokens` |

## 三、技术方案

### 3.1 改动点清单

| 服务 | 文件/类 | 改动类型 | 说明 |
|------|---------|---------|------|
| autofix-service | `llm/LlmStage.java` | 新增 | 阶段枚举 `DIAGNOSE/REVIEW/REVISE/PING`，token 归因的最小维度 |
| autofix-service | `llm/TokenUsage.java` | 新增 | 从响应体 `usage` 解析；`present` 标志把"缺字段"与"消耗为 0"区分开；`total_tokens` 缺失时由分项相加兜底 |
| autofix-service | `llm/TokenMeter.java` | 新增 | ThreadLocal 任务累加器：`begin/rename/record/end`；内含轮级 `Tally`（`describe()` 出日志、`toMap()` 进接口响应） |
| autofix-service | `llm/LlmClient.java` | 修改 | `chat()` 加 `stage` 参数；读 `usage` → 打调用级明细 → `TokenMeter.record`；新增 `logUsage()` |
| autofix-service | `pipeline/AutoFixPipeline.java` | 修改 | for 循环 `begin(指纹)` / finally `end()` 累加进 `Tally`；`processOne` 拿到 afNo 后 `rename`；轮级汇总进日志与 summary |
| autofix-service | `replay/PatchReplayService.java` | 修改 | `replay()` 既有 try/finally 里挂 `begin(afNo)` / `end()` |
| autofix-service | `llm/LlmClientTokenUsageTest.java` | 新增测试 | 7 例，本地 `HttpServer` stub 走真实 HTTP |
| autofix-service | `llm/TokenMeterTest.java` | 新增测试 | 10 例，累加与生命周期语义 |

### 3.2 接口设计

无新增接口。`/run/now` 与定时轮次的 summary **增加一个可选字段**（零调用时不出现）：

```json
"llmTokens": { "tasks": 3, "calls": 7, "promptTokens": 8100,
               "completionTokens": 15200, "totalTokens": 23300, "llmElapsedMs": 271000 }
```

### 3.3 数据库变更

无。本次只到日志与接口响应，不落台账（口径由需求方选定）。

若将来要按工单累计成本，机制是现成的：`FixRecordStore.migrate()` 的 `adds` 数组加 `{"prompt_tokens","INTEGER DEFAULT 0"}`、`{"completion_tokens","INTEGER DEFAULT 0"}` 两行即可——该迁移用 `PRAGMA table_info` 判存在再 `ALTER`，幂等且老库自动补列。

### 3.4 关键设计决策

**决策 1：用协议返回的真实值，不自建分词器估算。** `usage` 就是计费口径，任何本地估算（按字符数除 4 之类）都和账单对不上，反而误导成本判断。

**决策 2：ThreadLocal 累加器 —— 前提是全链路串行。** 成立依据：`@Scheduled(fixedDelay)` 单线程 + `AutoFixPipeline.running` 单飞闸门 + `processOne` 串行 for 循环；回放侧 `PatchReplayService` 同样单飞（并发直接返回 `BUSY`）。`@Scheduled` 线程与 HTTP 请求线程天然隔离，不会互相污染。`TokenMeterTest.meterIsIsolatedBetweenThreads` 把这个前提钉成测试。**若将来把 `processOne` 改成并行流，这个类必须同步改造**（累加器要跟着任务走而不是跟着线程走），已写进类注释。

**决策 3：`end()` 必须放 finally，且 `begin()` 对残留任务强制结算 + WARN。** 调度线程是复用的，漏清理会让下一条工单继承本条计数，表现为"第一条 token 特别高、后面越来越离谱"——日志上没有任何异常，只会据此得出错误的成本结论。`begin()` 的兜底不合并残留数字（否则每条工单的账都对不上），而是先结算旧任务再开新任务，让这笔消耗不凭空消失。

**决策 4：零调用静默。** 豁免 / 退避 / 观察态三条早退路径一次 LLM 都不调（`processOne` 注释原文："命中就不建上下文、不调 LLM"）。若照样结算，首夜那种一轮 155 事件、94% 被豁免的场景会被上百行 `0 tokens` 刷满，真正花钱的几条被彻底淹掉。轮级汇总同理，`Tally.isEmpty()` 时不输出。

**决策 5：计量先于 content 校验。** "无 content"的异常响应（被安全策略拦截、模型只回空串）同样已经吃掉整个 prompt 的输入 token，先记账再抛异常才不漏这笔钱。`usageIsRecordedBeforeContentValidation` 钉住这个顺序——有人把 `record` 挪到校验之后，测试立刻红。HTTP 非 2xx 则不记账（读 body 之前就抛了，没有可计量的响应）。

**决策 6：`usage` 缺失走 WARN 而不是静默记 0，并单独计数 `missingUsage`。** 静默 0 会让计量退化成"日志一切正常但数字全是假的"，而这种退化要等到拿它做成本决策时才被发现。`missingUsage > 0` 时任务级与轮级日志都追加提示"上述数字偏低"。

**决策 7：`stage` 只用于日志归因，绝不渗进请求体。** 多一个字段可能被严格的服务端拒绝，`requestBodyContractUnchangedByStageParameter` 断言请求体仍只有 `model/temperature/messages`。

### 3.5 上线步骤

本机常驻服务，重启即生效：停服 → `mvn test`（133 全绿）→ `mvn spring-boot:run` → `POST /test/llm` 看到调用级明细即验证通过。

**注意顺序**：`mvn spring-boot:run` 的 classpath 直指 `target/classes`，跑 `mvn test` 会重编该目录。必须先停服再跑测试，否则运行实例会进入"JVM 里旧类、磁盘上新类"的不一致状态。

### 3.6 回滚方案

计量是纯观测，不参与任何判定分支，回滚无业务风险：`git revert` 本次提交即可。若只想临时降噪，把 `LlmClient.logUsage` 的 `log.info` 降为 `debug` 即可，任务级/轮级汇总随之静默（`TokenMeter` 用的是 `log.info`，可同步调整 logback 级别）。

## 四、实测数据（2026-11-05）

| 场景 | 阶段 | 输入 | 输出 | 合计 | LLM 耗时 | 任务总耗时 | LLM 占比 |
|------|------|------|------|------|----------|-----------|---------|
| `/test/llm` 自检 | 自检 | 1554 | 88 | 1642 | 2395ms | — | — |
| 回放 AF-20261101-637 | 诊断 | 2346 | 5163 | 7509 | 90726ms | 91094ms | **99.6%** |

三条值得记录的观察：

1. **一次"极短 prompt"的自检吃了 1554 输入 tokens。** 发出去的 user prompt 只有 `请只回复一个JSON对象: {"ok":true}`（约 20 字符），其余全是 `DiagnosisPromptBuilder.SYSTEM_PROMPT` 的诊断人设。没有计量不会知道这件事——它意味着 system prompt 的长度是每次调用的固定成本底噪，压缩它对高频调用的收益最直接。

2. **`llmElapsedMs / elapsedMs = 99.6%`，把 T3 报告第六章的推测变成了实测。** T3 报告原话："前三类的耗时几乎全是 LLM 诊断本身"——当时是从总耗时反推的猜想，现在有了 LLM 净耗时字段，ABORTED 路径（诊断 + 一次 `git apply --check`）实测 LLM 占 99.6%，推测成立。这也说明**降低 ABORTED 类的耗时只能从诊断本身入手**（缩切片、换更快的模型），优化 git 或编译环节毫无意义。

3. **诊断阶段输出 > 输入（5163 vs 2346），与审查阶段的形态相反。** 诊断输出是含完整 patch diff 的大 JSON；审查/修订的输入才含完整 diff + 四要素 + findings。这个反差正是分阶段计量的价值——只看总量会以为成本主要在输入侧，实际诊断侧的成本在输出。

## 五、问题记录

| 问题现象 | 根因 | 解决 | 以后怎么避免 |
|----------|------|------|--------------|
| `usage` 字段被丢弃很久却无人发现 | `chat()` **零测试覆盖**：两个 prompt 契约测试只断言字符串、不发 HTTP，没有测试会去检查一个从未被读过的字段 | 新增 `LlmClientTokenUsageTest`，用本地 `HttpServer` stub 走真实 HTTP（照 `MrPublisherTest` 的路子），而不是 mock HttpClient | 与外部协议交互的方法必须有真实 HTTP 层的契约测试；mock 掉 HttpClient 就等于放弃了协议字段的全部断言 |
| `TokenMeterTest` 断言 `llmElapsedMs` expected 1200 but was 1500 | 手工累加时漏了 `MISSING` 那次的 300ms | 断言改 1500，并把逐项算式写进注释 | 写累加类断言前把算式写下来（同一类错误在 T4 的 `minGreenRounds` 轮次上已经犯过一次） |

## 六、遗留

1. **文档与代码不一致（本次发现，未改）**：主文档 [【需求】AutoFix自动化修复闭环V2.0](./【需求】AutoFix自动化修复闭环V2.0.md) 3.4 决策 4 声明「**Token 预算超限**」是审查硬终止条件之一，但 `ReviewPipeline` 里从来没有这个判定（只有 `maxRounds` 与 `minGreenRounds`）——此前无计量，该条件根本无法实现。本次落地后它第一次具备实现基础，可作为独立待办评估（终止阈值定多少需要积累几天真实数据）。
2. **流水线的 `rename` 路径未在真实环境验证**：本次实测走的是回放路径（`begin(afNo)` 直接用工单号）。常规调度两轮都是早退路径（豁免/退避，零 LLM 调用），没走到"生成 afNo + 调 LLM"的组合。`rename` 逻辑由 `TokenMeterTest.renameReplacesFingerprintWithTicketNo` 覆盖。
3. **未落台账、未折算金额**：按需求方选定的口径，本次只到日志与接口响应。要出"每天花了多少钱"，还需台账两列 + 模型单价配置。

## 七、日志形态与提交记录

### 7.1 三层日志的实际输出

调用级与任务级两行是 **2026-11-05 真实环境实测原文**（回放 AF-20261101-637）：

```
# 调用级
LLM 调用[诊断] model=qwen3.8-flash 输入 2346 tokens · 输出 5163 tokens · 合计 7509 tokens · 耗时 90726ms

# 任务级
[AF-20261101-637] LLM 任务消耗: 1 次调用 · 输入 2346 tokens · 输出 5163 tokens · 合计 7509 tokens
                  · LLM 净耗时 90726ms · 分阶段[诊断 1次(in 2346/out 5163)]
```

轮级汇总的格式如下，但**数字是示例而非实测**——截至本文写作时常规调度连着两轮都是
零 LLM 调用（17:11 那轮 39/39 全被豁免、17:53 那轮 2 条均退避不推送），按决策 4 零调用
不输出，所以这行日志在生产里还没真正出现过（其格式与累加口径由 `TokenMeterTest` 的
`tallyAccumulatesTasksAndIgnoresNull` / `tallyOmitsMissingUsageWhenAllPresent` 两例钉住）：

```
# 轮级（零调用时整行不出现）
本轮 LLM 消耗汇总: 3 个任务 7 次调用 · 输入 8100 tokens · 输出 15200 tokens · 合计 23300 tokens
                  · LLM 净耗时 271000ms
```

按工单查一条任务的全部消耗：`grep "\[AF-20261101-637\] LLM 任务消耗" logs/*.log`。
按阶段看成本分布：`grep "LLM 调用\[修订\]" logs/*.log`（修订轮的输入最贵，是首选优化对象）。

### 7.2 提交记录

| commit | 内容 |
|--------|------|
| `399defc` | feat: 代码与测试（8 文件 +782/-7；新增 `LlmStage` / `TokenUsage` / `TokenMeter` 三类，改 `LlmClient` / `AutoFixPipeline` / `PatchReplayService`，新增 17 例测试） |
| 本次 | docs: 本文档 |

**回滚**：`git revert 399defc` 即可，计量不参与任何判定分支，无业务风险（详见 3.6）。
