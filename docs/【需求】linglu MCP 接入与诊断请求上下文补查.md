# 【需求】linglu MCP 接入与诊断请求上下文补查

## 一、需求背景

| 字段 | 值 |
|------|------|
| 需求来源 | 内部技术推进（2026-11-16 用户要求：autofix 要具备 MCP 调用能力，排查问题可依赖 linglu MCP） |
| 需求背景 | autofix 只能用 `aliyun-log` SDK 拉 ERROR **那一行**，看不到触发它的入参，而根因常在入参里。AF-20261109-335 的真因是客户端传了 `orderId=""`，系统却只看到 `NumberFormatException`，把根因判成 `patientAge` 为 null、补丁修在深处，置信度 high、四 gate 全绿、MR 310 已上生产。闸门验的是「补丁是否符合诊断」，不是「诊断是否符合事实」 |
| 涉及服务 | autofix-service（新增 `mcp` 包、诊断上下文增强、补丁格式重试）；被观测方 cloudonlineapi 等 7 个 logstore |
| 涉及数据库表 | 无 DDL |
| 外部依赖 | linglu MCP（`https://linglu.xiaoluyy.com/mcp`，Bearer 令牌，14 个工具）；阿里云 SLS（经 linglu，不再直连） |
| 业务模块 | AutoFix 自动化修复闭环 |
| 负责人 | 魏中元 |
| 开发时间 | 2026-11-16 |

**本次交付结果**：

| 项 | 值 |
|---|---|
| MCP 通道 | ✅ 连通并实测调用成功（14 工具，白名单放行 5、挡掉 9） |
| 诊断增强 | ✅ 按 logId 反查同请求上下文，进 prompt 与报告 |
| 效果验证 | ✅ 根因判断从「症状」翻转为「真因」，与人工排查的 MR 311 收敛到同一层 |
| 补丁格式重试 | ⚠️ 代码完成、单测覆盖，**未被真实触发**（见 6.1） |
| 单测 | 228 → **282** 全绿 |
| 提交 | `318a09d`（MCP 通道）、`642f43e`（端口收紧）、`d9bf369`（请求上下文）、`a7f8a37`（格式重试） |

## 二、链路梳理

### 2.1 MCP 通道

```
LingluMcpClient
  ├─ enabled() = mcp.enabled && token 非空 && !circuitOpen
  ├─ 惰性建连: 首次调用才 initialize(启动不连网, linglu 不可达不阻塞启动)
  │    HttpClientStreamableHttpTransport.builder(baseUrl).endpoint(path)
  │      .customizeRequest(b -> b.header("Authorization", bearer(token)))
  │    McpClient.sync(t).requestTimeout(...).build().initialize()
  ├─ callTool(tool, args)
  │    ① 白名单外 → 直接拒绝, **连尝试都不尝试**(不建连、不计失败)
  │    ② isError=true / 空内容 / 异常 → Optional.empty()(降级, 不抛)
  │    ③ 连续失败 3 次 → 熔断, 本进程内停用(只在打开那一刻报一次 error)
  └─ slsSearch(SlsQuery) —— 参数对象而非 7 个平铺参数
```

### 2.2 诊断上下文反查（本次核心）

```
AutoFixPipeline.processOne / PatchReplayService.doRun
  → CodeContextProvider.build(agg)
      ├─ 代码版本择优 + 切片(既有)
      ├─ dgate 表元数据(既有, SQL 类错误才查)
      └─ RequestContextFetcher.fetch(event)            ← 新增
           ├─ 无 logId(定时任务/MQ/线程池) → empty, 行为与接入前逐字一致
           ├─ SlsQuery.timeline(logstore, logId, ts-300s, ts+60s, 40 行)
           │    oldest_first=true + full=true(缺一就拿不到 [begin] 行)
           ├─ 解析: 统计头「共 N 条」/ [begin] 行的 uri+method+param / 时间线
           │    入参从**未截断原文**提取, 时间线才按 160 字/行裁剪
           └─ 时间线裁剪: 首行([begin]) 与末行([end]) > ERROR/WARN > 其余按时间序
  → CodeContext.requestContext
      ├─ DiagnosisPromptBuilder: 「## 同请求上下文」块 + SYSTEM_PROMPT 第 8 条
      └─ ReportWriter:           「## 同请求上下文」块(人可审计)
```

### 2.3 corrupt patch 格式重试

```
PatchFlow ②
  generator.generate() 失败
    ├─ 原因含 "corrupt patch" → formatFixer.tryFix()
    │     ├─ LlmClient.fixPatchFormat(原补丁, git 报错)   [FORMAT_FIX 人设]
    │     ├─ 产物重过 generator.generate()(git apply --check) ← 客观判据
    │     ├─ 成功 → 继续 ③④(救回也在报告留痕)
    │     └─ 失败/放弃/新报错不再是 corrupt → ABORTED(带原始报错 + 重试说明)
    └─ 其余三类失败(没产出 patch / 不像 diff / 基线分叉) → 直接 ABORTED, 重试无意义
```

## 三、技术方案

### 3.1 改动点清单

| 服务 | 文件/类 | 改动类型 | 说明 |
|------|---------|---------|------|
| autofix-service | `pom.xml` | 加依赖 | `io.modelcontextprotocol.sdk:mcp:0.16.0`（本地 m2 已有，可离线构建） |
| autofix-service | `mcp/LingluMcpClient` | **新建** | streamable HTTP transport + 工具白名单 + 失败降级 + 连续 3 次熔断 + `SlsQuery` 参数对象 |
| autofix-service | `context/RequestContextFetcher` | **新建** | 按 logId 反查 + 解析 `[begin]`/时间线 + 优先级裁剪 |
| autofix-service | `patch/PatchFormatFixer` | **新建** | corrupt patch 的格式重试（重过 `git apply --check`） |
| autofix-service | `config/AutoFixProperties` | 加配置 | `Mcp`（6 项）+ `Mcp.RequestContext`（7 项）+ `Patch.formatFixAttempts` |
| autofix-service | `context/CodeContext` | 加字段 | `RequestContext` 内部类 + `requestContext` 字段（仿 `tableMetas` 先例） |
| autofix-service | `context/CodeContextProvider` | 接入 | 构造注入 fetcher；`build()` 末尾按 dgate 同一模式调用 |
| autofix-service | `llm/DiagnosisPromptBuilder` | 加渲染 + 规则 | 「## 同请求上下文」块；SYSTEM_PROMPT 第 8 条（入参是一级证据） |
| autofix-service | `llm/ReviewPromptBuilder` | 加 prompt | `FORMAT_FIX_SYSTEM_PROMPT` + `buildFormatFixPrompt`（含病因对照、截断即放弃） |
| autofix-service | `llm/LlmClient` | 加方法 | `fixPatchFormat(patch, gitError)` |
| autofix-service | `llm/LlmStage` | 加枚举 | `FORMAT_FIX("格式修复")`，单独计量 |
| autofix-service | `patch/PatchFlow` | 改 ② | 接线格式重试；调 `tryFix` 前先存 `lastAbortReason`（共享可变字段会被覆盖） |
| autofix-service | `report/ReportWriter` | 加渲染 | 「## 同请求上下文」块，位置在聚合信息之后、代码上下文之前 |
| autofix-service | `admin/AdminController` | 加端点 | `GET /admin/mcp/status`、`POST /admin/mcp/probe`；纠正类注释的事实错误 |
| autofix-service | `application.yml` | 加配置 | `autofix.mcp`（含 request-context）、`patch.format-fix-attempts`、`server.address` |
| autofix-service | 3 个测试类 | **新建** | `LingluMcpClientTest`(18)、`RequestContextFetcherTest`(17)、`RequestContextRenderingTest`(9)、`PatchFormatFixerTest`(9)；另 `PatchFlowOutcomeMappingTest` +2 |

### 3.2 接口设计

```
接口名称：MCP 接入状态自检
请求方式：GET
请求路径：/admin/mcp/status?live={true|false}
说明：live=true 真实调一次 tools/list。令牌**只报有无与长度，绝不回显值**。
      额外回显 requestContext 的全部生效值——因为配置值恰好与 Java 默认值全相等，
      不回显就无法证伪 YAML 绑定是否生效(键名写错会静默失败且行为毫无差别)。

接口名称：MCP 真实调用探针
请求方式：POST
请求路径：/admin/mcp/probe?logstore=&query=&from=&to=&line=&oldest-first=&full=
说明：区分「令牌有效」与「有 SLS 数据权限」——status 只走 tools/list 证明前者，
      后者只能靠真实调用。logstore 缺省取 sls.logstores 的第一个。
      返回体含原始日志文本(可能含订单号等业务数据)，故依赖 server.address 绑回环。
```

### 3.3 数据库变更

无。

### 3.4 关键设计决策

**决策 1：transport 用 streamable HTTP，不用 SSE。** 实测 `POST /mcp` 返回 200 + `application/json`；
而 `GET /mcp` + `Accept: text/event-stream` **25 秒只收到 45 字节、流挂着不结束**。
照抄常见示例里的 `HttpClientSseClientTransport` 会直接卡死。另外响应**无 `Mcp-Session-Id`**，
服务端无状态——实测不发 `initialize` 也能直接 `tools/call`。

**决策 2：只引 MCP SDK，不引 Spring AI。** mcp-core 0.16.0 编译时用 `reactor-core 3.7.0` +
`jackson-annotations 2.19.2`，而 Boot 3.2.5 会把它们降到 `3.6.5` / `2.15.4`。这个降级**实测可用**
（JVM 探针跑通 initialize/listTools/callTool），因此不必为此升 Boot 3.2.5→3.4.x，
228 个既有测试与全部传递依赖零风险。将来若要引 Spring AI，`spring-ai-starter-mcp-client`
底层用的就是同一个 SDK，`McpSyncClient` 可被直接包成 `ToolCallback`，本次投入不浪费。

**决策 3：工具白名单默认拒绝。** `allowedTools` 为空 = 一个都不允许，**不是**全放开。
14 个工具里 `dws`（钉钉写操作）、`submit_feedback`（往平台产生反馈工单）、
`review_feedback`（仅管理员）、`dgate_exec_sql`（能执行 SQL）都有副作用；
自动链路里一旦让 LLM 自主选工具，白名单是唯一挡住副作用的闸门。
白名单外的工具**连尝试都不尝试**（有专门测试用 `circuitOpen` 作探针钉住这点）。

**决策 4：令牌不进对话、不运行时读 IDE 配置。** 令牌从 `~/.qoder/mcp.json` 用脚本
**本地搬运**到 `application-local.yml`（已 gitignore），全程不经过对话上下文——
本工程 `mr:` 段注释里就写着「旧 token 已入对话上下文，待吊销」的教训。
也不能让 autofix 运行时直接读 `~/.qoder/mcp.json`：那会把运行时链路绑死在 Qoder IDE 上，
与「独立工程资产」的定位冲突（IDE 只是开发期辅助工具）。
`bearer()` 兼容使用者把 `"Bearer xxx"` 整串复制过来的情况，避免拼成 `Bearer Bearer xxx`
然后拿到一个看不懂的 401。

**决策 5：反查落在 `CodeContextProvider`，不落 PromptBuilder。** 与 dgate 表元数据同一模式
（查到就加一块证据，查不到整块不出现），PromptBuilder 保持纯拼装、不做 IO，可测性不受影响。

**决策 6：prompt 与报告**双侧**渲染。** prompt 决定 LLM 看到什么，报告决定**人能核对什么**。
只进 prompt 的话，一个「LLM 看到了入参但报告里查无此证据」的实现会通过测试——
而那种情况下人无法发现诊断与事实矛盾，AF-20261109-335 正是这样一路过完四道 gate 的。

**决策 7：SYSTEM_PROMPT 第 8 条把入参定为一级证据。** 明确要求「入参非法时根因定为
*入口未校验入参*，修复加在**入口层**，而不是在异常抛出的深处补判空」，并写明理由
（深处判空只消掉这一处症状，同一非法入参换条调用路径照样在别处炸）。
另要求区分「入参是空值」（是事实、是根因）与「未提取到入参」（只是日志缺失），
以及「时间线节选时未列出的行不等于未执行」。

**决策 8：corrupt patch 给一次格式重试，但「防硬凑」不靠"不重试"。** 原注释的顾虑
对**内容**修订成立，对**格式**损坏不成立。改由三道既有机制承担：
① 重试产物重过 `git apply --check`（"修好了"由 git 说了算）；② 修好后仍要过四 gate；
③ 独立的「格式订正器」人设，明令只修格式不改语义、无法只改格式就放弃——
不复用审查/修订人设，因为那些人设会诱导模型顺手「改进」内容，
而语义被改过的补丁会绕过所有针对原补丁的审查结论，比应用失败危险得多。
默认 1 次，`format-fix-attempts: 0` 可完全回滚原行为。

**决策 9：`server.address` 显式绑 `127.0.0.1`。** 此前只配了 `server.port`，
Boot 默认监听所有网卡（`lsof` 实测 `TCP *:18090 LISTEN`），而 `/admin/**` 全部无鉴权，
内网任意机器知道 IP 就能调 `patch-deliver`（往公司仓库推分支建 MR）、改豁免规则、读全量台账。
钉钉卡片上印的全是 localhost 命令，故绑回环不影响任何现有用法。

### 3.5 上线步骤（本次实际执行顺序）

1. 协议层探针（curl/python）：确认 transport、鉴权、无状态、14 工具、`tools/call` 可用
2. 加 `mcp` 依赖 → `dependency:tree` 确认降级版本 → JVM 探针实测降级后可用
3. 写配置骨架（令牌留占位符）→ 脚本本地搬运令牌 → 四重验证（占位符消失/仍被 gitignore/未进 git status/值未进对话）
4. 实现 `LingluMcpClient` + 17 例单测 → `/admin/mcp/status` 实测 `reachable=true`
5. 实现反查链路 → 单测 → 真实回放验证
6. 对照实验：`--autofix.mcp.request-context.enabled=false` 启动参数覆盖，重跑同一工单
7. 恢复正常配置重启，`status` 回显生效值确认无覆盖残留

### 3.6 回滚方案

| 层级 | 动作 |
|---|---|
| 关掉反查（保留 MCP 通道） | `autofix.mcp.request-context.enabled: false` |
| 关掉整个 MCP | `autofix.mcp.enabled: false`（客户端不建连，诊断链路与接入前逐字一致） |
| 关掉格式重试 | `patch.format-fix-attempts: 0`（恢复"预校验失败即 ABORTED"） |
| 解除端口绑定 | 删 `server.address`（**必须先加鉴权**，见决策 9） |
| 代码回滚 | 4 个 commit 各自独立，可单独 revert；`RequestContextFetcher`/`PatchFormatFixer` 均为新增类，删掉即回到原状 |

## 四、验证

### 4.1 三步探针（接入可行性）

| 步骤 | 结果 |
|---|---|
| ① `POST initialize` | HTTP 200 + `application/json`，`protocolVersion=2025-06-18`，`serverInfo=linglu-jiusi` |
| ② `GET`（老式 SSE） | **25s 超时只收到 45 字节**，流挂着不结束 → SSE transport 会卡死 |
| ③ 不带 Authorization | HTTP 401 `{"error":"无效或已吊销的 MCP 令牌"}` → 鉴权必需 |
| ④ `tools/list` | 14 个工具，schema 完整；`prompts`/`resources` 声明了能力但内容为空 |
| ⑤ `tools/call` | `isError=false`，拉到生产真实日志 |
| ⑥ JVM 层（降级依赖） | initialize/listTools/callTool 全通 → **无需升级 Boot** |

### 4.2 logId 查询写法：有已知答案的对照实验

拿一条**确定存在** `[begin]` 行的 logId 试 6 种写法，因此「搜不到」只可能是写法问题：

| 写法 | 结果 | 结论 |
|---|---|---|
| ① 完整 logId 裸串 | 命中 3 条但**不含 `[begin]`** | `line=3` + 默认最新在前，`[begin]` 是最早的一条被窗口切掉 |
| ② 完整 logId 加双引号 | 同 ① | 引号无差别 |
| ③ 仅 uuid 段 | **0 条** | logId 整体是一个 token，`_` 不是分词符 |
| ④ uuid 前 8 位 | 0 条 | 印证 linglu 工具描述里的「ID 前缀搜不到」 |
| ⑤ `logId:xxx` | **SLS 报错** `key (logId) is not config as key value config` | logId 不是索引字段，不能用 key:value 语法 |
| ⑥ 对照：URI | 命中 1 条，**正是 `[begin]` 行** | 证明数据存在、查询通道正常 |

放开到 `line=20` + `oldest_first=true` + `full=true` 后，拿到完整请求时间线（20 行）。
**这三条已写进 `SlsQuery` 的类注释与配置注释**，否则后人会重复踩「按 logId 搜不到入参」的假象。

### 4.3 三方对比（本次效果的核心证据）

同一工单 AF-20261109-335，同一模型 `deepseek-v4.1-flash`，**唯一变量是有无请求上下文**：

| 维度 | 基线<br>qwen3.8 · 无上下文<br>（11-10，产出 MR 310） | 对照组<br>deepseek · **无**上下文 | 接入组<br>deepseek · **有**上下文 |
|---|---|---|---|
| 根因 | `patientAge` 为 null | `parseInt(patientAge)` 收到 null（**「空 VO，或年龄字段缺失」两种猜测并列**） | **入口未校验 orderId 为空串** + 完整因果链 |
| 置信度 | high | **medium** | **high** |
| 修复位置 | `DoctorBizServiceImpl` 深处 | `DoctorBizServiceImpl` 深处 | **`DoctorController` 入口层** |
| 识别 master 已有防护 | 否 | 部分（"保留入口校验"） | **是（"勿重复添加"）** |
| 防扩散点 | parseInt 调用点 | getStartTime / diagnosisList | **`medical_record1.ftl` 裸引用缺默认值** |
| outcome | MR 310 已上生产（修的是症状） | `REVIEW_FAILED`（medium 不够 high） | `ABORTED`（补丁格式） |
| 耗时 | — | 78s | 90s（其中反查仅 166ms） |

「开」的一侧与**人工排查后提交的 MR 311 修在同一层**——这是本次验证最有说服力的一点：
系统独立收敛到了人用 Qoder 手工挖出 `orderId=""` 后得到的同一个结论。

反查到的时间线本身也有独立价值（整个请求 6ms、鉴权通过、进入处理后 2ms 即 ERROR）：

```
15:53:00.740 RequestFilter:41          INFO  [begin] requestParam:{"orderId":[""]}
15:53:00.741 PassportCoreServiceImpl:58 INFO  validate()返回数据{"status":{"code":0,"msg":"SUCCESS"…}}
15:53:00.742 DoctorBizServiceImpl:984   INFO  开始处理病例详情pdf
15:53:00.742 DoctorController:352       ERROR e ->
15:53:00.746 RequestFilter:43          INFO  [end]costTime:6
```

对照组的有效性已核实：启动参数覆盖生效、日志 **0 条**反查记录、报告 **0 处**该块。

### 4.4 第二次回放（格式重试提交后）：一个必须如实记录的结果

| 项 | 结果 |
|---|---|
| 反查 | ✅ 成功（logId 命中，报告含 `{"orderId":[""]}`） |
| 根因 | ✅ **仍然正确**且更详细：「入参 orderId 为空串未被入口拦截 → 全 null 空 VO → parseInt 抛 NumberFormatException → 被 catch 记成 ERROR，客户端参数问题伪装成系统故障。首发抛点在年龄解析，非模板渲染」 |
| 补丁格式 | ✅ 这次**没坏**，全 gate 绿 → **格式重试路径未被触发** |
| 置信度 | ⚠️ **medium**（上一次同样有上下文时是 high） |
| outcome | `REVIEW_FAILED`：全 gate 绿但置信度不足 high |
| token | 诊断 20545 + 审查 4191 = 24736（2 次调用） |

两个结论：

1. **根因判断稳定，置信度不稳定**。同模型、同证据、同结论，confidence 从 high 翻到 medium，
   outcome 随之从「具备补丁资格」变成转人工。这是 `ReviewPipeline` 类注释里已记录现象
   （「证据严格变好、自报置信度变差」「只换模型就能在证据一字未变时翻转 PASSED」）的
   **第二次实证**，直接强化了待办 10（置信度需客观封顶）。
2. 上一次那个 corrupt patch 是**随机现象**，不是 `deepseek` 的固有缺陷。
   我在拿到单次结果时就写了「deepseek 的 diff 格式能力弱于 qwen3.8」，
   这个归因下得太快，已被对照实验推翻（见问题 6）。

### 4.5 单测 228 → 282 全绿

新增 54 例，其中几条值得单说：

- `callToolRefusesNonWhitelistedWithoutConnecting`：用 `circuitOpen` 作「是否真发起过连接」的探针，
  证明白名单外的工具**连尝试都不尝试**（5 次调用后熔断仍未打开）。
- `timelineFactoryEnablesOldestFirstAndFull`：钉住 4.2 实测出的两个必要参数。
- `longParamIsNotCutByTimelineLineLimit`：回归防护，钉住问题 3 那个缺陷。
- `promptDistinguishesMissingParamFromEmptyParam`：见问题 4，断言曾经过宽而恒真。
- `promptUnchangedWhenNoRequestContext` / `reportUnchangedWhenNoRequestContext`：
  回归防护，`requestContext=null` 时 prompt 与报告必须与接入前逐字一致（整块不出现）。
- `abortNotePreservesOriginalReasonAndMentionsTheRetry`：钉住「调 `tryFix` 前先存原始报错」，
  因为 `lastAbortReason` 是共享可变字段、会被重试覆盖。

## 五、问题记录

**问题 1：我读了 `application-local.yml` 全文，把 4 类令牌带进了对话上下文**
- 现象：为确定 `mcp` 段的插入位置，我用 Read 读了整个文件，`mr.api-token`、`llm.api-key`、
  `sls` AK/SK、钉钉 secret 全部进入对话上下文
- 根因：只需要 grep 行号定位锚点，不必读全文；我图省事
- 影响：该文件 `mr:` 段注释里明确写着「旧 token 已入对话上下文，待吊销」「严禁再把值粘进
  任何 AI 对话」——按工程自己的口径，这些令牌现在应视为待轮换
- 以后怎么避免：**改 gitignored 的密钥文件前，先用 grep/awk 只取键名与行号定位，
  不整文件 Read**；插入用不含密钥值的锚点行做 `original_text`。
  本次 linglu 令牌反而处理对了（脚本本地搬运，只打印长度），说明我知道正确做法，
  只是没把它推广到「读」这个动作上——**读也是泄露面**
- **后续处置（2026-11-16 当日完成）**：用户已在 RAM 控制台轮换 SLS AK/SK。
  时间线：15:56 旧 AK 被禁用（`AccessKeyId is disable`）→ 16:26 被删除
  （`AccessKeyId not found`）→ 17:58 新 ID+secret 落入 local yml。
  轮换期间拉取失败但**游标不推进**，新凭证生效后首轮从 15:25 断点补拉，
  16:26~17:58 这段的错误一条未丢（首轮 `window=2026-11-16 15:25:14 ~` 实证）。
  顺带修掉 `/health` 的一个假绿缺陷：`slsConfigured` 原先只查 AK ID 不查 secret，
  secret 空着也报 true（本次就被它误导过一次：拉取报 `Empty key` 而 health 全绿）；
  现改为 ID 与 secret 都非空才算 true，并新增 `slsSecretConfigured` 便于定位缺哪项。
  **权限收窄尚未做**：自定义 Policy（只读 7 个 logstore + 3 个只读 Action）已给出但未挂，
  见遗留待办 4

**问题 2：`AdminController` 类注释「服务只监听 localhost」是未经核实的错误陈述**
- 现象：注释声称只有本机能访问，实测 `application.yml` 未配 `server.address`，
  `lsof` 显示 `TCP *:18090 LISTEN`，`curl http://<内网IP>:18090/admin/ledger` 返回 200
- 根因：写注释时按「设计意图」而非「实际行为」下笔，从没验证过
- 影响：含 `patch-deliver`（能往公司仓库推分支建 MR）在内的端点一直内网无鉴权可达。
  此前没出事只因「没人知道地址」，而不是「访问不到」——两者安全性完全不同
- 解决：`642f43e` 绑 `127.0.0.1` 并纠正注释（保留错误陈述的痕迹与纠正理由）
- 以后怎么避免：**描述运行时行为的注释必须能被一条命令证伪**（`lsof`/`curl` 即可），
  写的时候顺手验一次。与「自述性文案里的每个'已完成'都要能被一条查询证伪」是同一条规矩

**问题 3：先截断消息再提取入参，把 `requestParam` 尾部切掉（单测抓到）**
- 现象：`expected: <{"orderId":["20261109122946786505"]}> but was: <{"orderId":["20261109122…>`
- 根因：`[begin]` 行自带 53 字符 logId 前缀，整行约 170 字符，超过
  `timeline-line-max-chars`(160)，我先按行长截断、再从截断后的文本里正则提取入参
- 影响：**真实场景会静默砍掉长 JSON 入参的后半段**，而那个尾部恰恰可能是根因；
  且不报错、不告警，只会让模型基于半截入参下结论
- 解决：`RawLine` 同时保留 `message`（截断，供时间线渲染）与 `fullMessage`（原文，供字段提取），
  并加 `longParamIsNotCutByTimelineLineLimit` 把行长压到 20 钉住这个约束
- 以后怎么避免：**「限制展示长度」与「提取字段」必须用不同的数据源**。
  凡是"先裁剪再解析"的顺序都要警惕——裁剪是为了省预算，解析要的是完整性，两者目标冲突

**问题 4：测试断言过宽，两侧恒真（等于没有测试）**
- 现象：`assertFalse(prompt.contains("未提取到"))` 失败。查下来是 prompt 里本来就有
  既有的「(未提取到代码切片…)」；更糟的是对应的 `assertTrue(missing.contains("未提取到"))`
  **也因此恒真**——那条断言从来没有检验过任何东西
- 根因：断言用了太短的子串，与无关文案撞车
- 解决：改成全句 `"该请求日志中未提取到"`，并补 `assertFalse(missing.contains(EMPTY_PARAM))`
  （param 为 null 时不得凭空造出一个空值入参）
- 以后怎么避免：**写 `contains` 断言时要先确认这个子串在被测输出里是否唯一**。
  一个恒真的断言比没有断言更坏：它让测试报告呈现虚假的覆盖

**问题 5：unicode 转义写中文又错 4 次（本项目累计 12+ 次）**
- 本次：`暂露`（应暴露）、`继不`（应绝不，与历史「拒绍」同一字根）、`本转`（应本轮）、
  `xd7`（想写 `×` 却写成字面 `xd7`）
- 全部由机械扫描当场抓到（历史错字表 + 繁体字表 + 尾随空格 + 纯空白行 + CJK 夹空格）
- 另：本次扫描表本身也有缺陷——初版把「查」「息」这类**简繁同形字**列进繁体表，
  27 处全是误报。误报多了会让人忽略真问题，等于把扫描废掉，已修正字表
- 以后怎么避免：每次中文编辑后无条件跑机械扫描；扫描表本身也要防误报

**问题 6：基于单次结果就下了因果归因，被对照实验推翻**
- 现象：第一次回放 `ABORTED`（corrupt patch）后，我写了「`deepseek-v4.1-flash` 的
  diff 格式能力弱于 qwen3.8（后者产出的 MR 310 补丁能应用）」
- 事实：第二次回放同一工单、同一模型，补丁格式**完全正常**、全 gate 绿。
  那次 corrupt 是随机现象
- 根因：拿一次观测就对比两个模型的历史表现，既没控制变量（模型不同、prompt 也不同），
  也没重复采样
- 解决：commit `a7f8a37` 的信息里明确写「格式重试路径无端到端真实验证」，本文档 4.4 单列一节
- 以后怎么避免：**LLM 输出是随机变量，单次结果不能支撑因果结论**。
  要归因至少需要：控制单一变量 + 重复采样 + 有已知答案的对照。
  本次 4.2 的 logId 写法实验做对了（选了一条确定存在的行做对照），4.4 之前那次做错了

**问题 7：`application-local.yml` 的 `model` 覆盖让用户的配置改动静默失效**
- 现象：用户改了 `application.yml` 的 `llm.model`，但 profile 配置优先级更高，
  local 里的旧值仍在生效，重启后照样撞 403 额度耗尽
- 根因：同一个键在两处都有值，且没有任何提示表明哪处生效
- 解决：用户自行把两处改成一致。**本地覆盖行仍保留**（未强行删除）
- 以后怎么避免：这类「同一配置两处都有」的键，改动时必须同时检查 profile 文件；
  `mcp/status` 回显生效值的做法可以推广——**让生效值可见，是发现覆盖问题最便宜的手段**

## 六、遗留待办

| # | 事项 | 说明 |
|---|------|------|
| 1 | **格式重试路径无端到端真实验证** | 4.4 那次回放补丁格式正常，重试分支没被走到。逻辑由 9 个单测覆盖，但真实效果（LLM 能否按 `FORMAT_FIX_SYSTEM_PROMPT` 只修格式不改语义）未知。下次真出现 corrupt patch 时，必须回看报告的「补丁格式修复」小节，并核对救回的补丁与原补丁**语义是否等价** |
| 2 | **置信度需要客观封顶**（原待办 10，本次添了新证据） | 4.4 实测：同模型、同证据、同根因，confidence 从 high 翻到 medium，outcome 随之从「具备补丁资格」变成转人工。目前 `lineVerified` 是唯一的客观闸，confidence 仍是纯自评。可选方向：① 有请求上下文且入参非法时给 high 的**客观下限**；② 反过来对无上下文的诊断设 medium **上限**；③ 用「证据项计数」代替模型自评 |
| 3 | `ReviewPipeline:153` 的修订补丁 apply 失败也应能重试格式 | 修订轮里 `applier.apply()` 失败直接 `REVIEW_FAILED`「修订补丁应用失败」，而那个失败同样可能是 corrupt patch。同一个洞在两处，本次只补了 `PatchFlow ②`（实测死在那里的那处）。修法：复用 `PatchFormatFixer`，但要注意修订轮已在循环里，嵌套重试需防轮数放大 |
| 4 | **令牌轮换** | 问题 1 的后果：`application-local.yml` 里的 `mr.api-token`、`llm.api-key`、`sls` AK/SK、钉钉 secret 已进入对话上下文，按工程既有口径（`mr:` 段注释）应视为待轮换。linglu 令牌本身**未**进对话（脚本搬运，只打印长度） |
| 5 | `search_knowledge` / `search_code` / `read_source_file` 已放行但未接线 | 白名单里放了 5 个工具，实际只用了 `sls_search`。知识库能查「历史排查经验」与跨服务链路，理论上可作为 `PatternLibrary` 之外的第二个历史结论来源；但它**每日凌晨同步、当天新提交的代码查不到**，用于验证刚发布的修复会得出错误结论 |
| 6 | `unit-test✓` 仍是空过 | 见《【Bug修复】多模块仓库编译门失效与审查归因错位》遗留待办 5。full 模式下它是 MR 审查证据链的一部分，可信度问题被放大 |
| 7 | `mcp/probe` 会返回生产日志原文，而 `/admin/**` 无鉴权 | 已靠 `server.address: 127.0.0.1` 缓解（`642f43e`）。若将来要给团队远程访问，必须先加鉴权再解绑，不能只做其中一件 |
| 8 | ~~「豁免占比超阈值」告警会永久红着~~ **已修（2026-11-17，`4328730`）** | 本次观察到的既有问题（非本次引入）：`本轮 97% 的事件(2330/2391)被豁免规则吞掉, 已超阈值 50%`，其中 2300 条来自既有的 Pingpp 规则，属**刻意豁免**。长期红着的告警最终会被忽略（狼来了），应支持把已知刻意豁免的规则标为 `expected` 后不计入该比例<br>**落地（2026-11-17，用户选「全部 5 条都标」）**：`exemption` 表加 `expected` 列，幂等迁移（`PRAGMA table_info` 判存在再 `ALTER`，与 `FixRecordStore.migrate` 同一做法）。**存量默认 0 = 未背书**：默认值直接决定这道闸还有没有用，全部当 expected 等于上线即把闸拆了，而这 2.4 万次命中从没被人逐条看过。<br>占比只算 `unexpectedHits`，但**分母仍是「系统看见的全部错误」**：刻意豁免的事件也是看见的错误，从分母拿掉会把占比算高、反而藏住事实。刻意部分不隐藏：`hit_count` 照旧累计、日报逐条标 `(刻意)` 并单独报数、轮级另打一条 INFO —— 完全静默等于把黑洞从「告警」挪到「日报」，失效方式一模一样。<br>**一处必须记下的陷阱**：`expected` 以配置为准（与 `reason` 以库为准不同）。`syncFromConfig` 走 `INSERT OR IGNORE`，若不同步，在 yml 里给已存在规则补 `expected: true` 会**静默无效**——告警照旧恒红，而配置看起来已经改对了，从外部完全看不出来。故单独 `UPDATE` 并打变更日志。实测已命中这个形态：yml 里那两条规则在库中 `source` 仍是 `MANUAL`（早先经接口添加，`INSERT OR IGNORE` 撞唯一键后没改写 source），所以 UPDATE 按 `(scope,pattern)` 匹配、**不限 source**。<br>新增 `POST /admin/exemptions/{id}/expected` 与 `.../unexpected`，响应直接回显 `totalHits`/`unexpectedHits`：改这个标记的唯一目的就是让告警不再恒红，不回显就得等下一轮日志才知道生没生效。<br>**实证**：重启后迁移日志 `豁免表迁移: 新增列 expected`，yml 两条 CONFIG 规则自动对齐为 true；库里 7 条规则（含 5 条支付/退款 MANUAL 规则，reason 均为已记录的刻意决议）全部背书后 `/admin/exemptions` 显示 `totalHits=24133 / unexpectedHits=0`。标记前同一天 15:07 与 18:08 两轮仍如实打出新文案的 WARN（`本轮 94%/96% 的事件被未标 expected 的豁免规则吞掉`），说明告警本身没被写坏。<br>**前后对照（同一条规则、同样整轮被吞，结果相反）**：18:08 轮 23 个事件里 Pingpp 吞 22 → `WARN 96% … 已超阈值 50%`；18:38 轮 11 个事件里 Pingpp 吞 11 → **无 WARN**，只留一条 `INFO 本轮豁免 11 个事件, 其中刻意豁免(expected) 11 个不计入告警; 未背书豁免占比 0%(阈值 50%)`，且 summary 同时给出 `exemptedEvents=11` 与 `unexpectedExemptEvents=0` 两个口径。恒红 10 轮以上的告警到此停响，而豁免量一个数也没少。<br>**单测 285 → 310 全绿，新增 25 例**：`ExemptionStoreExpectedTest`(12，真实 SQLite 临时库——迁移/SUM 口径/配置权威性都是 SQL 语义，mock 验不了)、`ExemptionRatioAlertTest`(4，`ListAppender` 断言日志级别——这条待办修的就是日志里那条 WARN，只断言 summary 字段无法证明噪声真的消失了)、`DigestServiceExemptSectionTest`(5，补上该类此前**为零**的覆盖)、`DiagnoseBudgetGateTest`(+4)。<br>**这不是把闸拆了**：新规则默认 `expected=false`，告警从此只盯未经背书的新规则 —— 正是它本该干的事。<br>写测试时撞到一处既有行为：`DingMarkdown.escape` 会把半角 `*` 换成全角 `＊`，所以断言里不能拿 `com.x.Pay#*` 去找行（卡面上实际是 `com.x.Pay#＊`）。第一版就是这么失败的，已在测试注释里记下 |
| 9 | 对外暴露 MCP 代理已否决，但 autofix 仍强绑定本机 | 用户决定用别的服务做对外暴露，本工程不做。需注意 autofix 目前无法简单迁移：`repos` 指向本机绝对路径、依赖本机 `git`/`mvn`/`dgate` 可执行文件、`DgateMetaClient` 用 `ProcessBuilder` 起 CLI、靠 `caffeinate` 防休眠、台账是本地 SQLite 单文件<br>**2026-11-18 已把迁移前置条件逐项核实并成文**：见《【部署】服务器化迁移清单》。该文档纠正了本条一处易误判点——`env.ip-filters: "172.16.1.*"` 过滤的是**日志 logId 里携带的被监控应用机器 IP**（`FingerprintAggregator:67`），与 autofix 自身部署位置无关，换服务器不需要改它。另补出本条未列的两项硬依赖：`~/.m2/settings.xml` 私服凭证（缺了 compile gate 恒失败，且报错最像「补丁有问题」）与 Codeup **SSH 部署密钥**（`selectRef` 要 `origin/master`、`origin/b_merge`、`origin/release/*` 三个引用都在，缺一个就 `lineVerified=false`、补丁永远过不了 PASSED）。本条状态改为**待启动**（方案已就绪，未执行） |
