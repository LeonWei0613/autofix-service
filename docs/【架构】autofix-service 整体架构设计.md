# 【架构】autofix-service 整体架构设计

> **文档性质**：系统架构基线。写于 2026-11-18，对应代码 `1190326`；2026-11-23 复盘修订
> （数据流顺序对齐代码实测、配置段对账、补观察态存储形态/脱敏边界/试跑入口；
> 修 N6/N8——autoResolve 排除观察行 + 补齐参数绑定，见 §5.3）；
> 2026-11-30 增补：三级分级判定(AutoFixTierClassifier)、复现先行门(ReproductionVerifier)、
> 钉钉 Stream 入站通道(DingTalkStreamConsumer)、上线待发布清单(pending-release/deployed)、
> 敏感底线收窄(只守支付/安全)、LLM 切换 token plan 网关、可插拔交互通道架构(§十三.9)。
> 所有断言均对着源码核实并标注出处（类名/行号/commit）。代码演进后请同步本文——
> 与代码不符的架构文档比没有文档更坏，它会把人引向错误的方向。
>
> 单篇文档的历史脉络与逐次决策理由散落在 `docs/` 各篇（每篇对应一次改动），
> 本文只负责**当前形态的整体视图**与**跨模块的设计取舍**。
>
> 📐 **脱离技术栈的可复制视图见《【架构】autofix 可复制架构蓝图（能力环节抽象）》**：
> 那篇把系统解构为 8 个固定流程环节 × 13 个可插拔能力接口契约，并汇总了设计复查发现（含并发写台账、
> 失败指纹无重试、投递无重投等新发现）。要在任何新环境复刻本系统，读那篇；要理解/修改现有代码，读本篇。

---

## 一、系统定位与能力边界

**一句话**：从生产 SLS 的 ERROR 日志出发，自动完成「聚合去噪 → 定位代码 → LLM 根因诊断 → 生成补丁 → 四门审查 → 建分支提 MR」，人只负责点合并。

**当前形态是 V2.2 半自动闭环**：系统产出 MR，**合并动作必须由人执行**。V2.3 的免审自动合入未做，且分级机制已为它预留了台账口径。

### 能力边界（必须写清，因为 README 曾经写错过）

| 维度 | 实际能力 |
|---|---|
| 读 | SLS 生产日志、7 个被治理仓库的 git 对象、dgate 表元数据、linglu MCP |
| 写 | **会写**：隔离 worktree、`fix/AF-*` 与 `merge/AF-*` 分支、推送远端、创建 MR、钉钉卡片、本地 SQLite 台账 |
| 不写 | 被治理仓库的**开发者工作副本**（全程只读，靠 worktree 物理隔离）、生产数据库、生产代码 |
| 人工闸门 | MR 合并；`patch.mode=off/dry-run` 时连分支都不建 |

> ⚠️ 历史遗留：`README.md` 早期版本写着「本服务全程只读，不碰 git 写操作、不开 MR、不改代码」——那是 V1 的边界，**V2.2 起已不成立**。本次一并纠正。这类「按设计意图而非实际行为下笔」的陈述，本工程已在 `AdminController` 类注释上吃过一次亏（`642f43e` 修正的「服务只监听 localhost」未经核实）。

> **PII 脱敏**：聚合阶段对 message/exception/sql 原文做脱敏后才进指纹与报告（`mask` 段，`FingerprintAggregator.mask()`）。当前规则仅手机号——姓名/证件号/订单号未覆盖（复查 N5）。

### 试点范围

`patch.include-services` 当前限定 **cloudonlineapi / cloudmanageapi / cloudframeworkapi / cloudreportapi** 四个云系服务；`sls.logstores` 接了 7 个（另含 order-service / passport-service / data-service）。`chat-service` 已于 2026-11-10 从两处双双移除（不归属本团队），但 `repos` 映射刻意保留（惰性配置，不拉取该 logstore 就永不命中）。

---

## 二、总体架构

```mermaid
flowchart TD
    subgraph SRC["信号源"]
        SLS["阿里云 SLS<br/>prod-xiaolu-logback<br/>7 个 logstore"]
    end

    subgraph NOISE["降噪层(四道门, 顺序不可换)"]
        F["① filter<br/>抑制保护性异常<br/>聚合前丢弃·不计数"]
        EX["② exempt<br/>豁免规则(7 条)<br/>计数但不治理"]
        TR["③ transiency<br/>发版瞬时错误<br/>观察窗 35min"]
        DD["④ dedup + backoff<br/>同指纹退避重推"]
    end

    subgraph BUDGET["预算闸门"]
        BG["max-diagnose-per-run=10<br/>max-per-run(patch)=1"]
    end

    subgraph CTX["证据构建"]
        CCP["CodeContextProvider<br/>业务帧切片 + ERROR 记录点切片<br/>+ 版本择优 lineVerified"]
        RCF["RequestContextFetcher<br/>linglu MCP 按 logId 反查<br/>实际入参 + 执行时间线"]
        DG["DgateMetaClient<br/>表元数据(索引/行数/体积)"]
        PL["PatternLibrary<br/>patterns/*.md 历史结论"]
    end

    subgraph LLM["LLM 层"]
        DIAG["诊断<br/>四要素 + patch(unified diff)"]
        REV["审查 / 修订 / 格式修复"]
    end

    subgraph PATCH["补丁链路(PatchFlow ①~⑥)"]
        G1["① 分级 GradingDecider"]
        G2["② 生成 + 预校验"]
        G3["③ worktree + 应用"]
        G4["④ 四门审查 + 修订状态机"]
        G5["⑤ dry-run 止于此"]
        G6["⑥ 双基准分支 + MR"]
    end

    subgraph OUT["产出与存储"]
        CARD["钉钉卡片<br/>诊断卡 / 交付卡 / 日报"]
        RPT["报告 ~/.autofix/reports/"]
        DB[("SQLite 台账<br/>fix_record<br/>exemption<br/>pattern_case")]
        MR["Codeup MR → b_merge"]
    end

    subgraph INTERACT["可插拔交互通道"]
        CH["通道适配层<br/>(DingTalkStreamConsumer / 可换飞书·企微·Webhook)"]
        PARSER["ReplyIntentParser<br/>(通道无关·纯函数)"]
        CMD["ReplyCommandService<br/>(通道无关·复用已有服务)"]
    end

    SLS --> F --> EX --> TR --> DD --> BG --> CCP
    CCP --> DIAG
    RCF --> DIAG
    DG --> DIAG
    PL --> DIAG
    DIAG --> RPT
    DIAG --> CARD
    DIAG --> DB
    DIAG --> G1 --> G2 --> G3 --> G4 --> G5 --> G6 --> MR
    G6 --> CARD
    G4 --> DB
    CARD -.->|使用者 @机器人 对话| CH
    CH --> PARSER --> CMD
    CMD -->|豁免/已解决/直接修/已上线| DB
    CMD -->|直接修| G1
```

**分层原则**：降噪层全部在 LLM 之前。这是成本与信噪比的双重考量——四道门每拦下一条，就省一次「建上下文 + LLM 调用 + 卡片推送」。实测过连续 31 轮 100% 被豁免吃光，也因此催生了诊断预算闸门（见 §十三.6）。

---

## 三、包结构与职责

19 个包、60 个主类（另有 31 个测试类 / 318 例）。按数据流顺序：

| 包 | 职责 | 关键类 |
|---|---|---|
| `signal` | 信号采集与聚合 | `SlsErrorPuller`（拉取+游标）、`ErrorEvent`、`StackFrames`（堆栈解析，与指纹/豁免共用）、`FingerprintAggregator`（锚点去行号指纹） |
| `common` | 基础设施 | `ProcessRunner`（外部进程）、`Wildcards`（通配匹配）、`AdminBase`（回调 URL 拼装） |
| `exempt` | 豁免规则 | `ExemptionStore`（yml 声明 + SQLite 运行时双轨）、`ExemptScope`（5 种粒度） |
| `detect` | 瞬时错误判定 | `TransiencyDetector`（三信号：异常类型/时间聚集/框架层位置） |
| `context` | 证据构建 | `CodeContextProvider`（切片+版本择优）、`RequestContextFetcher`（MCP 反查）、`CodeContext` |
| `meta` | 数据库元数据 | `DgateMetaClient`（`ProcessBuilder` 起 dgate CLI） |
| `ledger` | 台账与知识 | `LedgerDb`（连接入口）、`FixRecordStore`（工单+状态机）、`ResolveStatus`、`PatternLibrary`（文件态模式库）、`PatternCaseStore`（模式成熟度）、`Pattern` |
| `llm` | 模型交互 | `LlmClient`、`DiagnosisPromptBuilder`、`ReviewPromptBuilder`、`LlmDiagnosis`/`LlmReview`、`TokenMeter`（分阶段计量）、`LlmStage` |
| `pipeline` | 主流程编排 | `AutoFixPipeline`（一轮的完整编排）、`GradingDecider`（diff 级分级）、`AutoFixTierClassifier`（问题级三级判定 T1/T2/T3）、`PatternMatcher`、`TriggerController`（`/health`、`/run/now`、探针） |
| `patch` | 补丁链路 | `PatchFlow`（①~⑥ 编排）、`PatchGenerator`（校验）、`PatchApplier`、`PatchFormatFixer`（corrupt 重试）、`WorktreeManager`、`WorktreeContext` |
| `review` | 审查门 | `ReviewPipeline`（多轮状态机）、`Gate`、`GateResult`（四态）、`CompileGate`/`UnitTestGate`/`SecurityScanGate`/`DiffChecklistGate`、`ReproductionVerifier`（复现先行门：红→绿客观证据） |
| `gitops` | git 与 MR | `GitBranchOperator`（双基准分支）、`MrPublisher`（Codeup oapi v1）、`GitCommand` |
| `replay` | 人工触发与复查 | `PatchReplayService`（REPLAY / DELIVER 两通道）、`RecheckService`（豁免工单定向复查） |
| `dingtalk` | **可插拔交互通道**（通道相关层） | `DingTalkStreamConsumer`（Stream 长连接收消息）、`ReplyIntentParser`（**通道无关**：意图解析纯函数）、`ReplyCommandService`（**通道无关**：命令路由到已有服务） |
| `report` | 报告落盘 | `ReportWriter`（双写：`~/.autofix/reports/` + 被治理工程 `.autofix/`） |
| `card` | 钉钉出站推送 | `CardBuilder`（诊断卡）、`DeliveryNotifier`（交付卡）、`DingTalkCardSender`、`DingMarkdown`（转义+超长截断） |
| `digest` | 日报 | `DigestService`（cron 9:00，全局快照 + 降噪机制可见性） |
| `admin` | 管理接口 | `AdminController`（20+ 端点，**无鉴权**，靠 `127.0.0.1` 兜） |
| `config` | 配置模型 | `AutoFixProperties`（21 个配置段 + `workdir` 标量，见 §十一） |

---

## 四、一轮调度的完整数据流

`AutoFixPipeline.scheduledRun()` 由 `@Scheduled(fixedDelay=1800000, initialDelay=15000)` 驱动（30 分钟一轮，启动 15 秒后首轮）。

```
① 读游标 state.json → 确定窗口 [from, to]
   游标不推进即不丢数据: 凭证失效/服务停摆期间的事件, 恢复后一次性补拉(已两次实测)
② SlsErrorPuller.pull() → List<ErrorEvent>
③ FingerprintAggregator.aggregate() → 指纹聚合(锚点去行号, 跨发版稳定)
④ reviewDueObservations() → 观察态到期复查(先于事件处理: 未再现的观察态才不会永远挂着)
⑤ orderByDiagnosePriority() → 按命中次数降序(稳定排序, 同次数保持原序)
⑥ for each agg → processOne():
     ① 豁免拦截(命中即 return, 不建上下文不调 LLM)
     ①.5 延迟确认(疑似瞬时 → 进观察态)
     ② 退避/去重判定(decide(): 要不要推 + 推完什么状态 + 第几次提醒)
     ③ 诊断预算检查(耗尽 → DEFERRED 顺延下轮)
     ④ 建上下文(CodeContextProvider + RequestContextFetcher + DgateMetaClient)
     ⑤ 模式库匹配(PatternMatcher)
     ⑥ LLM 诊断(四要素 + confidence + patch + suggestions)
     ⑦ 写报告(ReportWriter, 双写)
     ⑧ 推诊断卡片(CardBuilder + DingTalkCardSender)
     ⑨ 写台账(FixRecordStore.insert/bump, sent 如实记录⑧的投递结果)
     ⑩ 补丁链路(PatchFlow.tryPatch, mode≠off 且 patchReady 且过预算)
⑦ warnIfExemptionSwallowsTooMuch() → 豁免占比告警(只算未背书规则)
⑧ advanceResolveStatus() → 自动静默/自动转正(必须在游标落盘前)
⑨ saveCursor(to)
```

**顺序有三处是硬约束**：

- ⑦→⑧→⑨ 即「报告落盘 → 卡片推送 → 台账落盘」：报告必须先于推送（不可逆动作前证据必须已存在），推送必须先于台账——`insert` 的 `sent` 参数要如实记录投递结果，落账时结果必须已可得。曾把⑧⑨顺序写反过：按「先记账再行动」的直觉写文档，恰好与代码的真实取舍相反（2026-11-23 复盘修正）。
- `advanceResolveStatus()` 必须在 `saveCursor()` 之前。一旦游标落盘而推进失败，下一轮的 `last_seen` 已被刷新，静默阈值会被推远，问题永远转不成 SILENT。
- `advanceResolveStatus()` 有三重安全门，其中「本轮确实拿到了事件」这道最关键：SLS 查询条件写错或授权失效时返回的是**空结果而不是异常**，没有这道门，一次静默故障就能把整个台账刷成「已解决」。

**并发模型**：全链路串行。`@Scheduled(fixedDelay)` 单线程 + `running` 原子标志（并发直接返回 `BUSY`）。这是 `TokenMeter` 敢用 `ThreadLocal` 的前提。

---

## 五、三个状态机

### 5.1 工单状态机 `ResolveStatus`（10 态）

```mermaid
stateDiagram-v2
    [*] --> OPEN: 新问题推送
    OPEN --> FIXING: 人工标记处理中
    FIXING --> RESOLVED: 人工确认
    OPEN --> SILENT: 连续 silence-hours(72) 未复现
    SILENT --> RESOLVED: 满 auto-resolve-days(7) 自动转正
    SILENT --> OPEN: 又复现(机器猜错了, 不算复发)
    OPEN --> OPEN: 退避到期仍复现, 重推 push_count++
    RESOLVED --> RECURRED: 复现(推翻人的结论)
    IGNORED --> RECURRED: 复现
    WONTFIX --> RECURRED: 复现
    EXEMPTED --> RECURRED: 复现
    [*] --> SILENT: 疑似发版瞬时, 进观察态(复用 SILENT + note=observe=transient)
    SILENT --> TRANSIENT: 观察窗到期归零(自动归档)
    SILENT --> OPEN: 观察期内再现, 疑似被推翻(自动升级)
    TRANSIENT --> [*]: 再现则重新进观察态, 不按复发重推
```

> 注：`SILENT → RESOLVED` 这条自动转正边在 2026-11-23 前从未生效（`autoResolve` 参数绑定缺失，
> 每次静默返回 0——复盘 N8，已修，详见 §5.3）。

三个语义分组决定了统计口径：

| 分组 | 状态 | 含义 |
|---|---|---|
| `remindable()` | OPEN, RECURRED | 只有这两个会按退避提醒 |
| `terminal()` | RESOLVED, IGNORED, WONTFIX, EXEMPTED | 人/业务已下结论，复现即「复发」必须让人知道 |
| `guessed()` | SILENT | 机器猜的，复现只说明猜测不成立，回 OPEN 即可 |
| `countsAsValidBug()` | 排除 IGNORED/EXEMPTED/ARCHIVED/TRANSIENT | 误报是工具判错、豁免是判对了但不可动，两者都不进「待修问题」分母 |

**`ARCHIVED` 为什么必须单独一态**：这些行的指纹含行号（锚点算法变更前），与新算法算出的指纹永远对不上，既不会被 `bump` 也不会被改状态——是结构性僵尸。若以 OPEN 身份留着，会按 `first_seen` 霸占日报「长期未修」名额，而人对着它们什么也做不了。不直接删行是为了保留 `af_no` 与报告文件的对应关系。

**双口径统计**（`a50b986`）：`currentSnapshot()` 每指纹只取 `MAX(rowid)`，导致已 RESOLVED 的旧行被同指纹新行遮蔽、治理率恒显 0%。故 `Stats` 同时给 `resolved`（指纹口径）与 `resolvedTickets`（工单口径，按行计不去重）。指纹口径的 `resolveRate` 刻意不动——改它会破坏历史数字可比性。

### 5.2 审查状态机 `ReviewPipeline`

**通过条件（全部 AND）**：连续 `min-green-rounds`（默认 1）轮全绿 + 全 gate 绿 + 诊断 `confidence = high` + **`ctx.lineVerified`**。

两条本质护栏：

1. **无新证据终止**——修订轮必须产生新的可判定证据（新编译错误/新失败测试/新自审发现）。同一句 finding 连续两轮 = 空转，立即终止。「让 LLM 再看一遍」不算证据。
2. **轮数上限**（默认 5）只是成本护栏，不该成为常态出口。

`GateResult` 四态，其中 `fail` 与 `redline` 的区别是本质性的：

| 态 | 含义 | 后续 |
|---|---|---|
| `passed` | 绿 | 计入 greenStreak |
| `fail` | 黄：补丁**不够好** | 进修订轮，可能救回来 |
| `redline` | 红：补丁**不该存在**（安全/越界） | 立即终止转人工，修好也不许过 |
| `infra` | 判据失效（审查环境自身故障） | 立即终止，但转的是**工具链**不是补丁 |

`infra` 独立成态是事故驱动（`342420a`）：多模块仓库根目录没有 `pom.xml`，`CompileGate` 必然得到 "there is no POM in this directory"。这个报错按 `fail` 喂进修订轮造成双重损害——环境问题改不出 diff 白烧一轮 LLM；更糟的是把人引向排查补丁，而实际该修的是工具链。

### 5.3 观察态（延迟确认）

`TransiencyDetector` 三信号：A 异常类型（连接/加载/超时类，硬条件）、B 时间聚集（span < 10min，硬条件）、C 框架层位置（软条件，只提置信）。

判定为疑似后**不推不诊断**，进观察态 35 分钟（= 调度周期 30min + 余量），到期由 `reviewDueObservations()` 主动复查：归零 → `TRANSIENT` 归档；仍在 → 升级 OPEN 走正常链路。

观察态在台账里的存储形态是**复用 SILENT**：`resolve_status='SILENT'` + `note='observe=transient'` 标记 + `next_remind_at` 承载观察窗到期时刻（`insertObservation`），`dueObservations()` 靠 note 前缀筛查。复用而非独立成态是十态语义稳定的取舍；原边界：`autoResolve` 只按 `resolve_status='SILENT'` 筛选不看 note，且 `transiency.enabled=false` 时观察行无人复查——该场景下存量观察行 7 天后会被误转 RESOLVED（复盘 N6，2026-11-23 已修：`autoResolve` 显式排除观察行）。

修复 N6 时连带发现 **N8（更严重）**：`autoResolve` 原实现 3 个 SQL 占位符只绑了 2 个参数——未绑定参数在 xerial SQLite JDBC 下按 NULL 参与比较，`WHERE` 恒不命中，**每次调用静默返回 0，无异常无日志**。§5.1 状态机图里「满 7 天自动转正」这条边从未生效过（实证：生产日志零「静默转正失败」记录，台账 SILENT 长期堆积而 RESOLVED 全来自人工标记）。同日已修并补回归单测钉住（`FixRecordStoreTransientTest.observationRowExcludedFromAutoResolve`）。

设计要点：只判「疑似」交给观察窗，**不做类型豁免**（那是 `ExemptionStore` 的职责，会永久屏蔽）。分水岭是「短命聚集 vs 持续复现」而非异常类型——反例 AF-20261022-732 同类型异常持续 226 分钟，是真故障。

---

## 六、降噪体系：四道门为什么是这个顺序

| 门 | 位置 | 语义 | 代价 |
|---|---|---|---|
| `filter.suppress-exceptions` | **聚合前** | 业务代码主动抛的挡板/校验异常，**根本不算错误** | 不计数、不进台账 |
| `exempt` | 聚合后、诊断前 | 确实是错误，但业务上不治理 | 保留 `hit_count` 与 `reason` |
| `transiency` | 豁免后、退避前 | 发版窗口的时序噪声 | 进观察态，到期定去留 |
| `dedup` + `backoff` | 诊断前 | 同一问题的重复提醒 | 按退避序列，`push_count++` |

顺序不可换的理由：前一道门拦下的东西**不该被后一道门计数**。`filter` 拦的是「不是错误」，若放到 `exempt` 之后就会污染豁免命中数；`transiency` 放到退避之后，发版噪声就会占用退避计数，把真问题的重推时机推远。

四道门都在 LLM 之前，这也是诊断预算闸门能成立的前提——实测过连续 31 轮 100% 被豁免吃光，若在循环前预扣名额，真出问题时一条都诊断不了。所以**预算只在真的跑了诊断时扣减**（`Outcome.PUSHED` / `DRY_RUN`）。

### 豁免规则的双轨与可观测性

规则来源两处合并生效：`CONFIG`（yml 声明，进版本库可 review）与 `MANUAL`/`SINK`（运行时接口加的，只存 SQLite）。加载走 `INSERT OR IGNORE` 撞 `UNIQUE(scope,pattern)`，因此运行时停用的配置规则重启不会被重新启用；代价是改了 yml 里的 `reason` 不同步到已存在行（以库为准）。

**`expected` 是这条规则的例外**（`4328730`）：它以配置为准，启动时单独 UPDATE 对齐。否则在 yml 里给已存在规则补 `expected: true` 会静默无效——告警照旧恒红，而配置看起来已经改对了。

豁免最大的风险不是「没豁免掉」，而是「悄悄豁免掉了真问题」。因此保留四处可观测性：每条规则的 `reason`（必填）、`hit_count`（跨轮累加、重启不清零）、汇总卡占比告警、`expected` 标记。

---

## 七、补丁链路六段（`PatchFlow`）

| 段 | 动作 | 关键设计 |
|---|---|---|
| ① | **分级**（`GradingDecider`） | 在生成之前：REDLINE 根本不调 `PatchGenerator`，省一次 LLM |
| ② | **生成与预校验**（`PatchGenerator`） | `git apply --check` 严格模式；corrupt patch 给 `format-fix-attempts`(1) 次格式重试 |
| ③ | **worktree + 应用**（`WorktreeManager`/`PatchApplier`） | 隔离目录，主仓库工作副本全程只读 |
| ④ | **多轮审查**（`ReviewPipeline`） | 四门 + 修订状态机 |
| ⑤ | dry-run 止于此 | **分支/MR 是「碰远端」的分界线** |
| ⑥ | **双基准分支 + MR**（`GitBranchOperator`/`MrPublisher`） | `fix/AF-*` ← `origin/master`；`merge/AF-*` ← `origin/b_merge` + cherry-pick；MR 目标恒为 `b_merge` |

编排放独立类而不塞进 `AutoFixPipeline`：流水线主职责是「信号→卡片→台账」，补丁链路是它身后的重装部队——分钟级、带副作用、有独立失败语义。混在 `processOne` 里会让 400 行的流水线膨胀成不可读的巨型方法。

**全链异常隔离**：任何一步失败都不抛回流水线。工单（卡片+报告+台账）已经成立，补丁链路是增强交付，它的失败只降级交付物（报告里写明卡在哪一步），不作废工单。

### worktree 的物理隔离与一次事故

`git worktree add` 到被治理仓库同级 `.autofix-wt/{service}-{afNo}-{runId}`。一切修复动作（应用补丁/编译/测试/提交）都发生在 worktree 里，失败直接 remove 零残留——这是「不污染开发者 git status」的**结构性保证，不靠约定靠物理隔离**。

worktree 用 detached HEAD（基于 `origin/master`）：分支创建是 `GitBranchOperator` 的职责，在审查通过之后才发生——**审查不通过的补丁连分支都不该存在**。

路径带 `afNo` 与 `runId` 是事故驱动（`06c969c`）：旧实现路径按 service 派生且 `ensure()` 开头无条件 remove「清掉上个工单的残留」，同一 service 两条链路并发时（定时流水线 vs 手工回放），后启动的会把先启动**正在用**的 worktree 删掉。修法是把互斥做进路径本身，`remove` 只接受调用方自己拿到的 Path，结构上就无法删别人的。

也因此**刻意不做基于时间的 stale 自动清扫**：那次事故的直接凶手就是自动清理（remove 失败后 `deleteRecursively` 兜底强删）。再加一套按 mtime 判老的清扫，等于把同一类误删换个触发条件重犯——审查一轮可以跑 7 分钟以上，任何固定阈值都可能砍掉活着的 worktree。残留只 WARN 列出并打印确切的清理命令，由人决定。

---

## 八、四道审查门与三档分级

### 8.1 四门

| Gate | 判据 | 确定性 | 现状 |
|---|---|---|---|
| `CompileGate` | `mvn -q -f <pom> compile` | 确定性 | 正常。多模块仓库需按子模块定位 pom（`342420a` 修） |
| `UnitTestGate` | `mvn -q -f <pom> test -Dtest=<pattern>` | 确定性 | ⚠️ **仍是空过**（遗留待办 6），full 模式下它是 MR 证据链一环，可信度问题被放大 |
| `SecurityScanGate` | 敏感包/DDL/写库 DML/构建文件红线 | 确定性 | 正常。红线清单**硬编码**在代码里 |
| `DiffChecklistGate` | LLM 自审 diff | **随机** | 正常，但每轮都能生成新 nitpick |

`min-green-rounds` 默认 **1** 而不是 2（T3 实测修正）：前三门是确定性判定，同一补丁重跑结果必然相同，「再跑一轮」零信息增量；唯一随机的 `diff-checklist` 重跑只是再掷一次骰子，而 LLM 每轮都能生成新 nitpick，`greenStreak` 随时归零。T3 实测某工单第 3 轮全绿、第 4 轮又红，4 轮烧 1173s 仍失败。**「连续两轮全绿」度量的其实是裁判的方差，不是补丁的稳定性。**

兜底改由四处承担：`confidence=high`、`lineVerified`（客观）、full 模式 MR 由人工点合并、`pattern_case` 积累成熟度。

### 8.2 三档分级

判定对象是**补丁 diff 的性质，不是问题类型**。同一根因可对应安全修复（判空）或危险修复（改支付契约），所以「这个问题危险」没有意义，有意义的是「这个改动危险」。

三个维度按序评估：① 模式风险等级（REDLINE 模式直接红线）；② diff 性质（DDL/契约文件/敏感包/半径超限）；③ 兜底（`AUTO_CANDIDATE` 需同时满足模式声明且半径很小）。

**红线兜底清单硬编码在代码里而不依赖配置**：配置可以被误改放开，代码不能。敏感包清单在配置里可扩，但硬编码底线永远生效。

V2.2 阶段 `AUTO_CANDIDATE` 与 `SEMI` 走同一条流程（都人工合入）——免审合入是 V2.3 的事；分级先行是为了让台账从第一天就按三档记账，后续口径不断档。

---

## 九、证据构建：`lineVerified` 与 ERROR 记录点

### 9.1 版本择优与客观闸

生产未必跑 master（order-service 实测跑未合回主干的 release 分支），所以 `selectRef()` 对候选引用（配置的 `git.refs` + 最新 3 个 `origin/release/*`）逐个计分：对前 3 个业务帧看「堆栈行号是否落在该方法体行区间内」，命中数高者胜。

**全候选都不是全命中时 `lineVerified=false`**，由报告/卡片/prompt 显式标注「版本存疑，按方法名与语义定位，结论里不要引用具体行号」。

`lineVerified` 是 PASSED 的**客观闸**（`06c969c` 加入），理由见 §十三.5。

### 9.2 ERROR 记录点切片（`2cfd30b`）

业务帧只来自**异常的堆栈**，而堆栈是抛出那一刻的快照——捕获并打 ERROR 的代码不在里面。全局异常处理器（`@RestControllerAdvice`）是最典型形态：堆栈全是 Spring 参数绑定与 Filter，真正要改的 handler 一行都切不到。

而 prompt 第 7 条契约要求 diff 路径**逐字照抄切片标题里给出的相对路径**，模型没有该文件的切片，只能按第 38 条合法地把顶层 `patch` 留空 → 补丁链路 ABORTED「LLM 未产出 patch 字段」。**那是契约正确生效，不是模型偷懒。**

修法：`sliceLogSite()` 按日志自带的 `文件:行号` 定位源码，由 `appendLogSite()` 去重后追加在业务帧切片末尾。两个关键取舍：

- **小文件给全文**而非 ±16 行窗口：新增一个 `@ExceptionHandler` 要同时动 import 与方法体，只给窗口看不到 import 段，产出的 diff 会缺 import 而编译不过。
- **不参与 `selectRef` 计分**（硬性要求）：记录点方法名未知，只能按行号取窗口，`lineMatched` 恒为 false；而 `verified` 要求「定位到源码的帧全部对上」。混进去会让这类工单永远拿不到 `lineVerified`，结果是补丁永远过不了审查——**比原来的 ABORTED 更糟**。

影响面：location 落在 `*ExceptionHandler` 的非归档工单 19/180 ≈ 11%。实测 AF-20261117-294 修前 ABORTED（8.5s，1 次 LLM），修后 MR_CREATED（65s，四门首轮全绿，MR 320）。

### 9.3 请求上下文反查（`d9bf369`）

按 `logId` 通过 linglu MCP 的 `sls_search` 反查同一请求的全部日志，提取**实际入参**与执行时间线，作为独立证据块注入 prompt 与报告。无 logId（定时任务/MQ/线程池）时整块不出现，行为与接入前逐字一致（有回归单测钉住）。

价值实证：AF-20261117-294 靠它拿到 `{"doctorId":[...]}`，才确定是「客户端漏传 patientId」而非服务端逻辑错。

两个已修的细节：`RawLine` 同时保留 `message`（截断，供时间线渲染）与 `fullMessage`（原文，供字段提取）——「限制展示长度」与「提取字段」必须用不同数据源，先裁剪再解析会静默砍掉长 JSON 入参的后半段，而那个尾部恰恰可能是根因。

---

## 十、存储模型

### 10.1 SQLite 三张表（`~/.autofix/ledger.db`）

| 表 | 主键 | 用途 |
|---|---|---|
| `fix_record` | `af_no` | 工单。含 `fingerprint`/`anchor_key`/`hit_count`/`first_seen`/`last_seen`/`root_cause`/`confidence`/`push_status`/`resolve_status`/`push_count`/`next_remind_at`/`note`/`mode`/`branch_name`/`mr_url`/`review_rounds`/`merged_by`/`reverted`/`revert_of` |
| `exemption` | `id`，`UNIQUE(scope,pattern)` | 豁免规则。含 `reason`/`source`/`enabled`/`hit_count`/`last_hit_at`/`expected` |
| `pattern_case` | `case_id` | 模式成熟度案例（真实修复才记，回放不记） |

`note` 字段双重职责：一般备注 + 观察态标记（`observe=transient` 前缀，见 §5.3）——`dueObservations`/`markTransient` 靠它筛查，写这两处查询的人必须知道该约定。

选 SQLite 单文件而非 MySQL：零运维、单进程串行访问、备份即拷文件。代价是**强绑定本机**（换机器/丢库即静默失效），这是遗留待办 9 记录的内容。

两处 schema 迁移都用 `PRAGMA table_info` 判存在再 `ALTER`（`FixRecordStore.migrate`、`ExemptionStore.migrate`），而不是靠捕获异常——重复启动不该刷错误日志。

`reverted` / `revert_of` 为回滚预留：`revert_of` 记被回滚工单的 `af_no`，防回滚动作自己再开单死循环。

### 10.2 文件产物

| 路径 | 内容 |
|---|---|
| `~/.autofix/reports/AF-*.md` | 诊断报告（证据+切片+LLM 全文+补丁链路结论） |
| `~/.autofix/reports/backup/` | `patch-deliver` 覆盖原报告前的备份 |
| `~/.autofix/reports/replay/` | REPLAY 通道的不可变快照 |
| `~/.autofix/reports/deliver/` | DELIVER 通道快照 |
| `~/.autofix/reports/dryrun/` | 试跑报告 |
| `<被治理工程>/.autofix/AF-*_修复报告.md` | 报告双写（让开发者在自己工程里就能看到） |
| `~/.autofix/state.json` | 拉取游标 `lastPullTime` |
| `~/.autofix/logs/` | logback 文件日志 |
| `patterns/*.md` | 模式库（markdown + YAML frontmatter，**进版本库**） |

### 10.3 模式库为什么是文件不是表

模式定义是**知识**（人/agent 维护、要进版本库、要能 review），与豁免规则的「yml 声明式 + SQLite 运行时」双轨同构。模式**成熟度**（案例数/回滚率）是运行时累积的数据，落 `pattern_case` 表聚合查询，不在文件里冗余存计数——避免文件与库双写不一致。

纪律与台账一致：目录里有文件但解析失败 → **拒绝启动**（fail-fast，防止带着半套模式静默运行，分级判定在残缺知识上做决策）；目录不存在 → 空库运行，只 WARN 不阻断。

命中计数是内存态（重启清零），只服务「命中率入日报」的可见性；跨重启的成熟度统计是 `pattern_case` 的职责，两个口径不混用。

---

## 十一、配置体系

**21 个配置段 + 1 个标量键**（`application.yml` 全量占位 + `application-local.yml` 注入凭证，后者 gitignored）：

`sls` `mcp` `env` `mask` `repos` `git` `llm` `dingtalk` `dedup` `filter` `exempt` `transiency` `status` `digest` `pattern` `patch` `grading` `mr` `report` `schedule` `pipeline`，以及标量键 `workdir`。

其中 `pipeline` 段是诊断与推送的唯一数量护栏（`max-diagnose-per-run`），`patch` 段管补丁链路（含 `mode`、`include-services`、`max-per-run`），两者职责不同、不可互相替代——见 §十三.6。

**新服务接入 = `sls.logstores` 加一项 + `repos` 加映射**（+ 视需要加进 `patch.include-services`）。`repos` 的 key 必须与 logstore 名逐字一致（按 logstore 名反查），写反了不报错，只会「未找到仓库映射, 跳过代码上下文」。

### 配置优先级的一个已知坑

`spring.profiles.active=local`，`application-local.yml` 优先级高于主文件。同一个键两处都有值时，改主文件**静默无效**（11-16 实测：改了 `llm.model` 但 local 里的旧值仍生效，重启后照样撞 403 额度耗尽）。

应对手段：`/admin/mcp/status` 回显生效值——**让生效值可见，是发现覆盖问题最便宜的手段**，这个做法值得推广到其他易冲突的键。

---

## 十二、可观测性

| 手段 | 位置 | 作用 |
|---|---|---|
| `/health` | `TriggerController` | `ready` + 各配置就绪位（`slsConfigured`/`slsSecretConfigured`/`llmConfigured`/`dingtalkConfigured`）+ logstores + repoMapped + ipFilter |
| `/admin/stats` | `AdminController` | 双口径统计（含 `resolvedTickets`） |
| `/admin/mcp/status` | 同上 | MCP 接入状态，**绝不回显令牌值**，只报有无与长度 |
| 日报 | `DigestService`，cron 9:00 | 全局快照 + **让静默的降噪机制变得可见** |
| `TokenMeter` | 分阶段计量 | 每条工单的调用次数/输入输出/净耗时，轮级汇总 |
| 豁免占比告警 | 轮级 WARN + 日报 | 只算未背书规则（`4328730`） |
| 交付卡片 | `DeliveryNotifier` | 产出 MR/分支时推送，日报另有「待接手清单」 |

日报的设计理由值得单独说：钉钉 webhook 自定义机器人**只能发送，没有更新也没有撤回接口**，已经躺在群里的诊断卡片物理上改不了。所以「这个问题解决了没有」永远无法回写原卡片，唯一可行的办法是每天补发一张全局快照。

它同时承担另一个职责：**退避、豁免、自动静默都是「少发消息」，而少发消息最坏的失效方式是彻底不发消息**。日报每天准时出现，本身就是拉取与推送链路还活着的证据。

> ⚠️ 2026-11-18 实测：这个心跳信号自己断了而无人察觉——日报记录只在 11-11/12/13/17 出现过，11-18 因服务前夜 19:54 死亡而缺失。暴露出**缺存活探针**这一缺口（见 §十四）。

---

## 十三、关键设计决策与取舍

跨模块的、且「不写下来下次还会重新纠结一遍」的决策：

**1. 为什么补丁链路要 REPLAY / DELIVER 两个通道**
自然触发条件很苛刻（新指纹 + 过豁免 + 过退避 + 过观察态），干跑 6 天只触发 3 次且全 ABORTED。按这个频率攒够「补丁质量行不行」的判断样本要数周，而台账里已躺着几十条带完整证据的存量工单——把它们当样本池复用。
两通道区别只在「碰不碰远端」与「算不算一次交付」。REPLAY 四条边界缺一不可（不推卡片/不进 pattern_case/不写台账/结果只写独立快照），且**刻意跳过灰度白名单**——`include-services` 管的是「允许真实交付」的范围，拿交付闸门去限制验证范围，会把最大的样本池白白挡在外面。DELIVER 相反，**必须**过白名单。

**2. 为什么 `patch-deliver` 要 `confirm=<afNo>` 原样回传**
误触的代价是一个真实分支 + 一个真实 MR，所以要求把工单号再打一遍，而不是一个 `?force=true` 就能过。

**3. 为什么 MR 目标恒为 `b_merge` 且走双基准分支**
与团队发布分支规范一致：`fix/AF-*` 基于 `origin/master`（生产基线），`merge/AF-*` 基于 `origin/b_merge` 并 cherry-pick（测试基线，提前消化冲突）。生产走手动流水线发布 fix 分支，不建 MR。

**4. 为什么 MR 走 Codeup oapi v1 而非 GitLab 兼容层**
实测 `codeup.aliyun.com/api/v4` 会 302 跳登录。中心版统一接入点是 `openapi-rdc.aliyuncs.com` + `x-yunxiao-token` 头。

**5. 为什么 `confidence=high` 之外还要 `lineVerified`**
`confidence` 是模型**自评**的（prompt 原文「依据证据充分度自评」），`confidenceLabel()` 只做字符串归一化，全链路没有任何客观封顶。AF-20261106-425 实测出三组反常组合：陈旧基线+旧模型=medium；同一份证据换新模型=high；修好 remote 让基线变最新+四 gate 全绿，反而又回 medium。
即**证据严格变好、自报置信度变差**，而只换模型就能在证据一字未变时翻转 PASSED。`lineVerified` 由 `CodeContextProvider` 对前 3 个业务帧逐帧核对行号算出，不受模型影响。（这条缺口本身仍是遗留待办 2：`confidence` 至今没有客观封顶，11-16 又复现了一次 high→medium 翻转。）

**6. 为什么需要诊断预算闸门**
`patch.max-per-run` 只管补丁链路，而**诊断与卡片推送此前没有任何闸门**——三道降噪门之后每条新指纹都会无条件跑一次 LLM 诊断（实测约 90s / 7509 tokens）并推一张钉钉卡片。接大流量 logstore 时这就是失控点：8h 回看窗口一次性涌入几十个新指纹，单轮能拖到 45 分钟，而**卡片推送是不可逆的**。

**7. 为什么豁免/延迟确认/退避不占诊断预算**
这三条早退路径一次 LLM 都没调。让它们占名额等于把预算白送给噪声——实测有过连续 31 轮 100% 被豁免吃光，若在循环前预扣名额，真出问题时一条都诊断不了。

**8. 为什么 `expected` 默认 false**
默认值直接决定告警还有没有用。把存量规则全部当 expected 等于上线即把闸拆了，而那 2.4 万次命中从没被人逐条看过。默认 false = 告警继续响，再由人逐条背书。**漏标只会让告警多响一次（吵但不漏），错标则是永久静音。**

**9. 为什么占比告警的分母不扣除刻意豁免**
分母是「系统看见的全部错误」。刻意豁免的事件也是看见的错误，从分母拿掉会把占比算高，反而藏住「已背书那部分占比很大」这个事实。刻意部分单独报数、日报逐条标 `(刻意)`——完全静默等于把黑洞从「告警」挪到「日报」，失效方式一模一样。

**10. 为什么 `TokenMeter` 敢用 `ThreadLocal`**
全链路串行：`@Scheduled(fixedDelay)` 单线程 + HTTP 触发单飞（并发直接返回 `BUSY`）。同一线程内一次只有一个任务在跑。`begin` 放 try 之外、`end` 放 finally 之内——调度线程是复用的，漏清理会让下一条工单继承本条的计数，而那种错误在日志上完全看不出来。

**11. 为什么 `DingMarkdown.escape` 要把 `*` 换成全角 `＊`**
防止钉钉把它当 markdown 强调符号吃掉。副作用：断言里不能拿 `com.x.Pay#*` 去匹配卡片文本（实际是 `com.x.Pay#＊`），写测试时踩过。

**12. 为什么交互通道设计为可插拔而非钉钉专用**
接入钉钉 Stream 的核心目的是让使用者能**通过对话方式对问题卡片进行快速处置**（豁免、直接修、复查、标记已上线），而非仅靠后台 API 或定时任务被动等待结果。但钉钉只是第一个落地通道，不是绑定依赖。

交互层刻意拆为三层，只有最外层是通道相关的：

```text
┌──────────────────────────────────────────────────┐
│ 通道适配层（可替换）                                │
│  DingTalkStreamConsumer / 未来: 飞书 / 企微 / Webhook │
└──────────────────────────────────────────────────┘
                    ↓ 传入原始文本
┌──────────────────────────────────────────────────┐
│ 意图解析层（通道无关，纯函数）                        │
│  ReplyIntentParser: AF号 + 动作 + 备注 + 时间窗      │
└──────────────────────────────────────────────────┘
                    ↓ 传入结构化 Intent
┌──────────────────────────────────────────────────┐
│ 命令路由层（通道无关，复用已有服务）                    │
│  ReplyCommandService → Ledger/Exemption/Patch      │
└──────────────────────────────────────────────────┘
```

- **通道适配层**（`DingTalkStreamConsumer`）：负责长连接/消息接收/会话白名单/去重/回复推送。替换通道时只改这一层。
- **意图解析层**（`ReplyIntentParser`）：纯函数，输入文本输出 `Intent(action, afNo, note, window)`，与钉钉/飞书/企微的协议完全无关。新通道直接复用。
- **命令路由层**（`ReplyCommandService`）：把 Intent 映射到已有的确定性服务方法（`markStatus`/`exempt`/`patch-deliver`/`recheck`/`markDeployed`），不造新逻辑。新通道直接复用。

**要接新通道（如飞书机器人），只需实现一个适配器**：收消息 → 剥掉 @前缀 → 调 `ReplyIntentParser.parse(text)` → 调 `ReplyCommandService.execute(intent)` → 把结果文本推回去。Parser 和 CommandService 零改动。

这个设计的出发点是：**“对话式问题处置”是能力，不是钉钉的功能**。无论用哪个 IM，使用者都应该能在聊天窗口对着卡片说“豁免”、“直接修”、“已上线”——通道只是管道，管道可以换。

---

## 十四、已知局限与遗留待办索引

完整清单见 `docs/【需求】linglu MCP 接入与诊断请求上下文补查.md` 第六章、`docs/【优化】诊断预算闸门与信号源扩容.md` 第六章。此处只列影响架构判断的：

| 项 | 影响 | 状态 |
|---|---|---|
| **服务非常驻** | 进程生命周期绑在启动它的 shell 会话上，会话回收即收 SIGTERM。实测 11-17 死亡 2 次，累计断档 21h+，导致日报断供、状态机积压 28 张 | 本地 launchd 方案未落地；服务器方案见《【部署】服务器化迁移清单》 |
| **缺存活探针** | `Restart=always` 能拉起「崩溃」，拉不起「起不来」。日报是事实上的唯一心跳信号，而它自己断了 4 天无人察觉 | 未做 |
| `unit-test✓` 空过 | 四门里有一门恒真，MR 证据链存在假绿灯 | 遗留待办 6 |
| `confidence` 无客观封顶 | 同证据可因换模型翻转 PASSED，是链路上最大随机源 | 遗留待办 2，已两次实证 |
| 格式重试路径无端到端验证 | 逻辑有 9 个单测覆盖，但真实效果（LLM 能否只修格式不改语义）未知 | 遗留待办 1 |
| `/admin/**` 无鉴权 | 含能推分支建 MR 的 `patch-deliver`、能读生产日志原文的 `mcp/probe`。靠 `server.address: 127.0.0.1` 缓解 | 遗留待办 7，**是服务器化路线 B 的硬前置** |
| 强绑定本机 | `repos` 绝对路径、依赖本机 `git`/`mvn`/`dgate`、台账单文件 SQLite、macOS 靠 `caffeinate` | 遗留待办 9，迁移清单已成文 |
| 令牌待轮换 | `mr.api-token`/`llm.api-key`/钉钉 secret 于 11-16 进过对话上下文 | 遗留待办 4，2026-11-18 用户决定暂不做 |

---

## 附：管理接口全景

`/admin/**` **全部无鉴权**，靠 `server.address: 127.0.0.1` 限制暴露面。

| 端点 | 作用 | 副作用 |
|---|---|---|
| `GET /health` | 健康与配置就绪 | 无（注意在 `/admin` 之外） |
| `POST /run/now?dryRun=` | 手动触发一轮（`dryRun=true` 试跑：不动游标/绕过降噪/不推卡/不写台账，补丁链路止于不碰远端，报告落 dryrun/） | 实跑写台账、可能推卡片；试跑无副作用 |
| `POST /test/sls` `/test/llm` `/test/card` | 单点探针 | `/test/card` 会真推群 |
| `GET /admin/ledger` `/admin/stats` `/admin/{afNo}` | 台账查询 | 无 |
| `POST /admin/{afNo}/status?to=` | 改工单状态（严格解析，未知值不回落 OPEN） | 写台账 |
| `POST /admin/{afNo}/exempt` | 标豁免并可沉淀 LOCATION 规则 | 写台账 + 可能新增规则 |
| `GET/POST /admin/exemptions` | 规则列表/新增 | 写库 |
| `POST /admin/exemptions/{id}/enable` `/disable` | 启停规则 | 写库 + reload |
| `POST /admin/exemptions/{id}/expected` `/unexpected` | 刻意豁免标记 | 写库 + reload |
| `GET /admin/mcp/status` `POST /admin/mcp/probe` | MCP 状态/实调 | **probe 返回生产日志原文** |
| `POST /admin/digest` `GET /admin/digest/preview` | 发日报/预览 | 前者真推群 |
| `POST /admin/{afNo}/review` | 单独重跑审查 | 跑 mvn |
| `POST /admin/{afNo}/patch-replay?confirm=` | REPLAY 通道 | 不碰远端、不写台账 |
| `POST /admin/{afNo}/patch-deliver?confirm=` | DELIVER 通道 | **推分支 + 建 MR + 写台账 + 推交付卡** |
| `POST /admin/{afNo}/merged?by=` | 标记 MR 已人工合入 | 工单转 RESOLVED，记 `merged_by` |
| `POST /admin/{afNo}/escalate` `/reverted` | 升级/回滚登记 | 写台账 |
| `GET /admin/pattern-stats` | 模式成熟度 | 无 |
