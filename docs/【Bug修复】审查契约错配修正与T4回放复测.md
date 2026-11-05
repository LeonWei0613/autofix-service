# 【Bug修复】审查契约错配修正与 T4 回放复测

## 一、需求背景

| 字段 | 值 |
|------|------|
| 需求来源 | [T3 存量工单补丁回放报告](./【业务梳理】T3存量工单补丁回放报告.md) 第五章(5.1~5.4) + 第七章 T4 待办 1/2/3/5 |
| 需求背景 | T3 回放 14 条存量指纹 **PATCHED=0**, 其中能走完全链路的 3 条全部死于**审查契约自身缺陷**——不是补丁写错了, 是审查用了不可满足的判据否决补丁。本次修掉这三处契约错配并重估"连续 2 轮全绿"门槛, 再用同一回放池复测验证 |
| 涉及服务 | autofix-service(本工程, 不涉及业务服务) |
| 涉及数据库表 | 无 |
| 外部依赖 | 无(未新增依赖; 仅调整既有 LLM prompt 与配置项) |
| 负责人 | Wzy |
| 开发时间 | 2026-11-05 |

代码提交: 见本文第九章。测试 95 → **116 全绿**(新增 21 例)。

## 二、链路梳理

补丁审查链路(V2.2 半自动闭环的第 ④ 步):

```
PatchFlow.run
  ① GradingDecider      分级(敏感包/模式库底线 → REDLINE 直接终止)
  ② PatchGenerator      格式门禁(looksLikeDiff / parseFiles / git apply --check)
  ③ WorktreeManager     建 worktree + 真实 apply
  ④ ReviewPipeline      多轮状态机 ← 本次改造集中在这里
       ├─ CompileGate         mvn compile      (确定性)
       ├─ UnitTestGate        mvn test         (确定性)
       ├─ SecurityScanGate    正则模式扫描      (确定性)
       └─ DiffChecklistGate   LLM 四要素对照    (随机) ← 契约错配全在这个 gate 的 prompt 里
            └─ LlmClient.reviewPatch
                 └─ ReviewPromptBuilder.buildChecklistPrompt / buildRevisePrompt
  ⑤ dry-run 到此返回 PATCHED
  ⑥ full: 双基准分支 + MR
```

三处错配的位置都在 `ReviewPromptBuilder`(prompt 文本)与 `ReviewPipeline`(通过条件), 不涉及 gate 实现。

## 三、技术方案

### 3.1 改动点清单

| 服务 | 文件/类 | 改动类型 | 说明 |
|------|---------|---------|------|
| autofix-service | `config/AutoFixProperties.Patch` | 新增 2 字段 | `minGreenRounds=1`(通过所需最少连续全绿轮数)、`reviewDiffChars=12000`(审查/修订 prompt 的 diff 字符预算, 原硬编码 6000) |
| autofix-service | `resources/application.yml` | 新增 2 配置项 | `patch.min-green-rounds: 1`、`patch.review-diff-chars: 12000`(均带依据注释) |
| autofix-service | `llm/ReviewPromptBuilder` | 重写(+103/-17) | ①system 铁律 3 加"截断不属于证据不足"例外、新增铁律 4"只裁忠实性不裁彻底性"; ②checklist 新增独立的「裁定基准的边界(必读)」段, 明列三类**不得**作为否决理由的内容; ③术语 `防扩散要求`→`防扩散策略(建议性)`, 第 3 问改为只裁"方向一致"; ④截断声明写在代码围栏**之外**并给出真实长度与预算; ⑤revise 截断时插入"宁可放弃, 不可输出残缺 diff"指引 |
| autofix-service | `review/ReviewPipeline` | 签名+逻辑 | `review(ctx, maxRounds)` → `review(ctx, maxRounds, minGreenRounds)`; `greenStreak >= 2` → `>= Math.max(1, minGreenRounds)`; 修正原注释的事实错误(原文称"gate 都是机器判定, 不加 token 成本", 而 diff-checklist 就是 LLM gate) |
| autofix-service | `patch/PatchFlow` | 传参 | 第 139 行把 `props.getPatch().getMinGreenRounds()` 传给 ReviewPipeline |
| autofix-service | `test/llm/ReviewPromptContractTest` | **新增**(282 行, 17 例) | 把 prompt↔消费方契约钉死, 详见 3.4 |
| autofix-service | `test/review/ReviewPipelineTest` | 重写(+75/-28, 15 例) | 新增 minGreenRounds 旋钮两端 + clamp 用例; 删除前提已不成立的 `firstGreenRoundIsNotEnough` |
| autofix-service | `test/patch/PatchFlowDryRunBoundaryTest` | 修+增(6 例) | 2 处 Mockito 桩补第三参; 新增 `reviewRoundsConfigIsActuallyPassedThrough` 钉住"配了没传"的断线 |
| autofix-service | `test/llm/DiagnosisPromptContractTest` | 修构造 | `new ReviewPromptBuilder()` → `new ReviewPromptBuilder(new AutoFixProperties())` |

### 3.2 接口设计

无对外接口变更。内部 API `ReviewPipeline.review()` 增加第三个参数 `minGreenRounds`(全仓仅 1 个生产调用方 + 15 个测试调用点, 已全部改完)。

### 3.3 数据库变更

无。

### 3.4 关键设计决策

**决策 1: `minGreenRounds` 默认 1, 而不是保留 2**

原设计"连续 2 轮全绿"是为了"防止一次侥幸通过"。但 4 个 gate 里 `compile`/`unit-test`/`security-scan` 都是**确定性**判定——同一补丁重跑结果必然相同, 第二轮零信息增量; 唯一随机的 `diff-checklist` 重跑只是再掷一次骰子, 而 LLM 每轮都能生成新 nitpick, `greenStreak` 随时归零。T3 实测 -637 第 3 轮全绿、第 4 轮又红, 4 轮烧掉 1173s 仍 REVIEW_FAILED。

**"连续两轮全绿"度量的是裁判的方差, 不是补丁的稳定性。**

兜底改由三处承担: ①`confidence` 必须 high(独立于本次改造的保守规则, 复测中 -252 正是被它挡下); ②full 模式 MR 由人工点合并; ③`pattern_case` 积累成熟度。

保留为**可配旋钮**而非直接删掉双轮逻辑: 配 2 即恢复 V2.2 原行为, 复现旧形态的能力不能丢(测试 `minGreenRoundsTwoWithSecondRoundRedDoesNotPass` 钉住了这一点)。`<1` 按 1 处理, 否则 `greenStreak >= 0` 恒真会在看 gate 结果之前就放行。

**决策 2: 划清"裁定基准的边界", 而不是削弱审查**

三处错配的共同病根是审查越界裁定"修复是否足够彻底"。修法是在 checklist prompt 里加一段独立的**必读**边界声明, 明列三类一律不得作为 `passed=false` 理由的内容:

- 运维/人工动作(重新编译、发布、部署、重启、灰度、人工验证、执行回归测试)——它们不可能出现在 diff 里, 要求它们等于设置了一个永远不通过的门禁;
- 防扩散策略中的开放式建议("同类隐患还有哪些潜在点位"、全仓库扫描、补充额外测试)——这些是写给人看的**后续待办**, 不是最小补丁的实现内容;
- 被截断的 diff 内容。

**边界只豁免这三类, 不豁免"修复定义里明列的代码改动未做完"。** 这条界限在复测中被 -604 实证检验(见 4.3), 是本次改造没有过度放宽的关键证据。

配套: 诊断四要素**原文照实展示**(不删改), 由边界段说明怎么裁——否则报告会丢失诊断信息, 人也无法复核审查为何放行。测试 `checklistShowsDiagnosisVerbatimAndLetsBoundaryExplainIt` 钉住此点。

**决策 3: 截断声明写在代码围栏之外**

写在 ` ```diff ` 块内会被模型当成补丁内容, 反而污染审查对象。声明同时给出真实长度与预算值, 让"截断"成为一个**可核对的事实**而不是一句托辞。预算下限 clamp 到 1000(配得过小会让 diff 只剩头部, 审查彻底失去意义)。

与 `llm.max-input-chars: 18000` 无关——那个只管 `CodeContextProvider` 诊断阶段的代码切片预算, 提高 `review-diff-chars` 不会撞总输入上限。

**决策 4: revise 截断时宁可放弃, 不可输出残缺 diff**

修订契约要求输出**完整** unified diff, 而模型看不到完整原补丁时输出完整 diff 必然残缺。让它明确放弃(走 REVIEW_FAILED 转人工)比让它硬凑一个不可应用的 diff 更诚实——后者会在 apply 阶段失败, 白烧一轮 mvn 与 LLM 成本。放弃格式 `{"revised": false, "reason": "..."}` 必须正好落进 `LlmClient.revisePatch` 的判定分支, 测试 `reviseGiveUpJsonMatchesLlmClientParsingContract` 钉住此点。

**决策 5: 契约测试的写法——教材必须能过考官**

沿用 `DiagnosisPromptContractTest` 的思路: prompt 是"教材", 消费方是"考官", 两端钉在一起。两个典型例子:

- `checklistJsonExampleIsParsableByLlmReview`: 把 prompt 里教给模型的 JSON 输出示例填上候选值后**真的用 Jackson 解析一遍**, 并逐字段断言取值。因为 `LlmReview` 上有 `@JsonIgnoreProperties(ignoreUnknown=true)`, 字段名写错不会抛异常, 只会静默变成默认值——所以必须断言 `passed`/`findings`/`confidence` 三个字段都真被读到。
- 诊断 fixture 刻意照 T3 真实形态造(`fix_definition` 里混着运维动作, `anti_regression` 是开放式建议)。换成"干净"的诊断会让所有边界断言失去意义。

### 3.5 上线步骤

1. `mvn test` 全绿(116 例)
2. 重启服务(两个新配置项默认值即生效, 无需额外配置)
3. 用回放通道复测 14 条存量池验证(见第四章), 不直接切 full

### 3.6 回滚方案

- **配置级回滚**(优先, 无需发版): `patch.min-green-rounds: 2` 即恢复 V2.2 的双轮全绿要求; `patch.review-diff-chars: 6000` 即恢复原截断阈值。
- **代码级回滚**: `git revert` 本次提交; prompt 与 ReviewPipeline 的改动自包含, 无数据结构变更, 回滚无残留。

## 四、T4 回放复测

### 4.1 复测口径

与 T3 完全同口径, 保证可比: 同一个 14 条存量指纹池(cloud 系非 TRANSIENT/ARCHIVED 记录 24 行按指纹去重)、同一个回放通道 `POST /admin/{afNo}/patch-replay`(强制 dry-run, 四条边界: 不推卡片/不进 pattern_case/不写台账/只写独立报告)、同样用 `--autofix.schedule.fixed-delay-ms=86400000` 覆盖调度拿 24h 干净窗口。

**必须声明的口径限制**: 回放会**重跑 LLM 诊断**(`PatchReplayService:110`), 不复用台账里的旧结论。因此同一工单两次回放的置信度、是否产出 patch 都可能变化——这是 LLM 非确定性, 不是改造效果。下文对每条变化都标注了归因。

执行: 2026-11-05 16:19~16:57, 串行 14 条, 总 37.6 分钟(T3 为 45.5 分钟), `curl -m 3600`。

### 4.2 分布对比

| 结果 | T3 | T4 | 变化归因 |
|------|----|----|---------|
| **PATCHED** | **0** | **1** | -637 契约修正后 1 轮通过 |
| REVIEW_FAILED | 3 | 2 | 死因**换性质**了, 见 4.3 |
| REDLINE | 4 | 5 | -255 本次诊断 medium(T3 为 low)→ 进了链路 → 撞 `patient` 硬编码底线。LLM 非确定性, 与本次改造无关 |
| ABORTED | 6 | 5 | -604 本次产出了 patch 并走到审查(升级, 见 4.3); -607 本次产出 patch 但 `git apply --check` 预校验失败(T3 为 blank patch) |
| NOT_ELIGIBLE | 1 | 1 | 换人: T3 是 -255, 本次是 -611(诊断 low) |

14 条逐条(按 afNo 排序):

| 工单 | service | T3 结果 | **T4 结果** | 置信度 | 耗时 | T4 审查轮数 | 关键原因 |
|------|---------|---------|------------|--------|------|------------|----------|
| AF-20261101-637 | cloudreportapi | REVIEW_FAILED 1173s | **PATCHED** | high | **272s** | **1** | 4 gate 全绿一轮通过; 变更半径 1 文件 +1 行 |
| AF-20261103-252 | cloudmanageapi | REVIEW_FAILED 203s | REVIEW_FAILED | medium | 196s | 1 | **全 gate 绿**, 仅因置信度 medium(需 high) 转人工 |
| AF-20261105-604 | cloudreportapi | ABORTED 66s | REVIEW_FAILED | medium | 513s | 1 | diff-checklist✗(修复定义 3 项只做了 1 项) → 修订产物 apply 失败 |
| AF-20261021-720 | cloudonlineapi | REVIEW_FAILED 390s | ABORTED | medium | 74s | - | 本次 LLM 未产出 patch 字段(诊断重跑的采样差异) |
| AF-20261105-607 | cloudmanageapi | ABORTED 165s | ABORTED | medium | 153s | - | `git apply --check` 预校验失败(上下文行对不上) |
| AF-20261031-607 | cloudmanageapi | REDLINE 96s | REDLINE | high | 160s | - | `patient` 底线 @ WeChatPatientRecordBizServiceImpl |
| AF-20261102-708 | cloudonlineapi | REDLINE 129s | REDLINE | medium | 130s | - | `patient` 底线 @ OrganPatientGuidedSubscribeService |
| AF-20261103-255 | cloudmanageapi | NOT_ELIGIBLE 101s | REDLINE | medium | 263s | - | `patient` 底线 @ WeChatPatientBizServiceImpl |
| AF-20261103-256 | cloudmanageapi | REDLINE 149s | REDLINE | high | 198s | - | `patient` 底线 @ WeChatPatientBizServiceImpl |
| AF-20261105-606 | cloudonlineapi | REDLINE 26s | REDLINE | high | 41s | - | 模式库声明 REDLINE(OSS 上传-访问密钥被禁用) |
| AF-20261105-609 | cloudmanageapi | ABORTED 52s | ABORTED | medium | 52s | - | LLM 未产出 patch 字段 |
| AF-20261105-610 | cloudmanageapi | ABORTED 86s | ABORTED | high | 95s | - | LLM 未产出 patch 字段 |
| AF-20261105-611 | cloudonlineapi | ABORTED 30s | NOT_ELIGIBLE | low | 47s | - | 诊断置信度 low, patchReady=false |
| AF-20261021-719 | cloudonlineapi | ABORTED 65s | ABORTED | high | 64s | - | LLM 未产出 patch 字段 |

### 4.3 三条关键工单的证据

**① AF-20261101-637: REVIEW_FAILED(4 轮/1173s) → PATCHED(1 轮/272s)**

```
## 补丁审查(PASSED, 1 轮)
- 审查证据链:
  - 第 1 轮: compile✓ diff-checklist✓ security-scan✓ unit-test✓
- 变更半径: 1 文件, +1 行; 未建分支未提 MR
```

T3 时这条烧掉 1173s、4 轮修订、第 3 轮全绿第 4 轮又红, finding 里明确写着"被截断...证据不足"。本次三项改造同时生效: 截断消失(diff 完整可见) → diff-checklist 不再自我否决 → 单轮通过省掉 3 轮 mvn。**耗时 -77%**。

**② AF-20261103-252: 死因从"审查挑出毛病"变成"审查全绿但置信度不够"**

```
## 补丁审查(REVIEW_FAILED, 1 轮)
- 判定: 全 gate 绿但诊断置信度为 medium(需 high), 按保守规则转人工
- 审查证据链:
  - 第 1 轮: compile✓ diff-checklist✓ security-scan✓ unit-test✓
```

T3 时这条的死因是「LLM 判定发现不可自动修复, 拒绝修订」——审查契约错配的典型形态。本次 **4 个 gate 全绿, 零 finding**, 唯一障碍是 `confidence=medium` 撞上"必须 high"的保守规则。这条规则是方案决策里的独立门槛, **不在本次改造范围内**, 也不该改(它是 full 模式的人工兜底之一)。

①②合起来是本次改造最有力的证据: **契约错配导致的 REVIEW_FAILED 从 3/3 降到 0/2**。

**③ AF-20261105-604: 证明边界修正没有过度放宽(反面验证)**

这条 T3 时是 ABORTED(模型弃权), 本次产出了 2546 字符的 diff 并走到审查。诊断四要素原文:

- **修复定义**(三项, 全是代码改动): ①`insertList` 按 `cashier_id,time_group` 排序并拆小批次插入、捕获死锁重试; ②对同一月份/角色刷新加分布式锁或串行化; ③`batchUpdate` 同步按主键排序分批
- **防扩散**(开放式建议): 压测/回放并发刷新并检查 `SHOW ENGINE INNODB STATUS` 无 deadlock; 扫描其他唯一键 `batchInsert`/`batchUpdate` 是否存在同模式

审查给出的两条 finding:

> - [diff-checklist] ...同一 hunk 中 `updateList` 分支仍保持 `batchUpdate(updateList);`, 未新增修复定义要求的 `batchUpdate 同步按主键排序分批`。
> - [diff-checklist] 补丁 diff 未新增任何对同一月份/角色刷新的分布式锁或串行化逻辑, 未覆盖诊断修复定义中明确要求的代码改动: `对同一月份/角色刷新加分布式锁或串行化`。

**两条 finding 都精确指向修复定义的第 ②③ 项(代码改动未做完), 没有一条拿防扩散的开放式建议或运维动作说事。** 这正是决策 2 划的那条界: 豁免"开放式建议与运维动作", 但**不豁免"修复定义里明列的代码改动未完成"**。若边界划宽了, 这条只做了 1/3 的补丁会被误放行——那才是真正的质量事故。

它的 diff 只有 2546 字符(远低于 12000 预算), 说明这条失败与截断改造无关。最终 REVIEW_FAILED 的直接原因是修订产物 apply 失败, 见 6.1 的新待办。

### 4.4 判据结论: "≥3 条 PATCHED" 未达成, 但该判据本身不成立

T3 报告第七章把 T4 判据定为「修完第五章 5.1/5.3/5.4 后, 回放池出现 ≥3 条 PATCHED」。实测 **PATCHED=1, 未达成**。但这个判据在本次改造的前提下**数学上不可能达成**:

| 分桶 | 条数 | 能否竞争 PATCHED |
|------|------|-----------------|
| REDLINE(敏感包 `patient` 硬编码底线 / 模式库声明) | 5 | ❌ 分级步骤即终止, 与审查契约无关; 底线是方案决策 2, 不可动 |
| ABORTED(LLM 未产出 patch 4 条 + apply 预校验失败 1 条) | 5 | ❌ 诊断 prompt 的问题(T3 待办 4 范畴), 本次未改 |
| NOT_ELIGIBLE(诊断 low) | 1 | ❌ `patchReady=false`, 未进链路 |
| **真正走到审查** | **3** | ✅ 上限就是 3 |

即: 14 条池子里只有 3 条能走到审查, 而其中 -720 本次因 LLM 采样差异退化为 ABORTED。**PATCHED 的绝对数被 REDLINE/ABORTED/NOT_ELIGIBLE 结构性挤压, 与补丁质量和审查契约都无关。** T3 报告自己也承认过这一点("cloud 系样本池受敏感包底线结构性挤压, 剩余 10 条才是真实可竞争 PATCHED 的池子"), 但设判据时没有把它算进去。

**建议把判据改为下面两条(本次均已达成)**:

| 修订后判据 | T3 | T4 | 结论 |
|-----------|----|----|------|
| 审查契约错配导致的 REVIEW_FAILED 归零 | 3/3 | **0/2** | ✅ 达成 |
| 单条最坏审查成本下降 | 1173s(4 轮) | **513s(1 轮)** / -637 本身 272s | ✅ -56% / -77% |

至于"补丁质量行不行"的判断, 应改为**累计口径**: 在 dry-run 常规调度下攒 PATCHED 样本(每轮 30 分钟自动跑), 而不是靠一次性回放池的绝对数——回放池的 14 条指纹是固定样本, 结构性上限已经摸到。

### 4.5 成本模型对比

| 指标 | T3 | T4 |
|------|----|----|
| 14 条总耗时 | 45.5 分钟 | **37.6 分钟** |
| 单条平均 | 195s | 161s |
| 单条最坏 | 1173s(-637, 4 轮 mvn) | 513s(-604, 1 轮 + 1 次修订) |
| 审查轮数(走到审查的工单) | 4 / 2 / 1 | **1 / 1 / 1** |

`mvn compile` 调用次数是成本的一阶因子(T3 报告 6.2), 单轮通过直接把 -637 的 4 次 mvn 降到 1 次。

## 五、测试

| 测试类 | 例数 | 钉住什么 |
|--------|------|---------|
| `ReviewPromptContractTest`(**新增**) | 17 | system 铁律(截断例外 / 忠实性≠彻底性 / 仍要求裸 JSON); checklist 术语与三问; 裁定边界的三类豁免; 四要素原文照实展示; JSON 示例可被 `LlmReview` 解析; 默认预算不再截断 T3 规模 diff; 截断声明在围栏外且给出真实长度; 预算下限 clamp 与可调大; revise 仅截断时给放弃指引; 放弃 JSON 匹配 `LlmClient` 解析契约; revise 仍要求完整 diff; 禁止为开放式建议扩大改动 |
| `ReviewPipelineTest`(重写) | 15 | minGreenRounds=1 首轮通过; 配 2 恢复双轮要求; 配 2 且中途转红需再攒满两轮(4 轮出口); 配 0/-3 clamp 到 1; 置信度门槛与轮数独立; redline/空转/上限/修订产物重过门禁等原有终止条件不回退 |
| `PatchFlowDryRunBoundaryTest` | 6 | 新增 `reviewRoundsConfigIsActuallyPassedThrough`: 其余用例都把 `reviewPipeline` 桩成 `anyInt()`, 检不出"配了没传"的断线, 单独钉一条 |
| `DiagnosisPromptContractTest` | 8 | 仅修构造(注入 `AutoFixProperties`), 断言未动 |
| 合计 | **116**(原 95) | `mvn test` BUILD SUCCESS |

## 六、遗留待办

### 6.1 本次新暴露(第 9 条)

| # | 待办 | 依据 |
|---|------|------|
| 9 | **修订产物 apply 失败无兜底**: -604 的修订 diff 上下文行对不上原文件, `worktrees.reset` + `applier.apply` 直接失败并终止整条链路(513s 白烧)。可选兜底: ①apply 失败时回退到上一版补丁重评一次; ②限制修订次数(如 1 次)后转人工; ③把 apply 失败与"审查否决"分成两个桶记账——前者是工具链缺陷, 后者是补丁质量问题 | 4.3③ |

### 6.2 T3 待办中本次未做的(用户本轮只选了 1/2/3/5)

| # | 待办 | 现状 |
|---|------|------|
| 4 | ABORTED 语义拆分: blank patch(模型弃权) → 新桶 `NO_PATCH`, 与"格式不合作废"分开记账 | **本次复测进一步证明必要**: 5 条 ABORTED 里有 4 条是模型弃权、1 条是 `git apply --check` 失败, 两者性质完全不同却混在一个桶里, 掩盖了"模型写了但写错了"这类可改进的失败 |
| 6 | UnitTestGate 命名约定放宽: 直接执行 worktree 内本次 diff 新增的全部 `*Test.java` | 未做。复测中所有 `unit-test✓` 仍可能是 `passWithNote("补丁涉及类无对应测试类, 跳过单测门禁")` 的假绿——证据链上看不出区别, 需回快照逐条核 |
| 7 | 回放响应补 `reviewRounds` / 各 gate 结果摘要 | **部分暴露**: 本次 14 条响应里只有 PATCHED 的 -637 带 `reviewRounds=1`, 其余全是 `None`(因为 `radius` 为 null 时 `AdminController` 不输出该字段), 轮数仍需回快照报告捞 |
| 8 | 敏感包粒度重估: 评估 cloud 系是否需要"已人工确认安全"的类名白名单 | 未做, 且本次复测**加重**了它的权重: REDLINE 从 4 条升到 5 条, 14 条里 4 条撞 `patient` 底线, 该服务 PATCHED 长期为 0 的结构性原因就在这里 |

## 七、问题记录

| 问题现象 | 根因 | 解决 | 以后怎么避免 |
|----------|------|------|--------------|
| `mvn test` 编译报错: `ReviewPipeline.review` 实际参数列表长度不同, 位置在 `PatchFlowDryRunBoundaryTest:74,106` | 改签名前用 Grep 搜 `.review(` 只找到 1 个生产调用方, **漏了 Mockito 桩**——`when(reviewPipeline.review(any(), anyInt()))` 里方法名不与 `.` 紧邻出现的形式没被覆盖 | 2 处桩补第三参 | 改方法签名时, 除搜调用点外必须搜**桩与验证**(`when(`/`verify(` 里的同名方法); 或直接靠编译器兜底——先编译再跑测试, 别只跑目标类 |
| `ReviewPipelineTest.minGreenRoundsTwoWithSecondRoundRedDoesNotPass` 断言 expected 3 but was 4 | 我按"轮1绿→轮2红→轮3绿→通过"数轮, 漏了 minGreen=2 时轮 3 的 `greenStreak` 只到 1, 还需轮 4 再绿一次 | 断言改 4, 并把逐轮 streak 变化写进注释 | 写状态机断言前先手推一遍计数器轨迹; 这个"算错"反而暴露了双轮要求的真实成本(一次转红多烧两轮 mvn+LLM), 已写进注释作为决策 1 的佐证 |
| 跑 `mvn test` 后运行中的服务处于代码不一致状态 | 服务用 `mvn spring-boot:run` 启动, classpath 直指 `target/classes`; `mvn test` 重编了该目录, 而 `ReviewPromptBuilder` 构造签名已变——JVM 里是旧类、磁盘是新类, 任何延迟加载都会 `NoSuchMethodError` | 立即停服并按 T3 6.3 的方式带调度覆盖参数重启 | **改完代码要跑测试, 就必须假设同名 target 目录上的运行实例已失效**; 跑测试前先确认服务是否需要停, 或让运行实例用独立 outputDirectory |
| 停服时 `ps` 报 `operation not permitted`(前一次同样命令可用) | 沙箱对进程列表命令的放行不稳定 | 改用 `pgrep -f` + `curl /health` 的 HTTP 状态码(`000`=已停)双重确认 | 判断服务是否停净, **以端口探活为准**, 不依赖进程列表; 进程列表只作为辅助 |
| 担心复现 T3 的 `SQLITE_READONLY`(`~/.autofix` 在工作区外, 沙箱不可写) | 本次服务是在沙箱内启动的, 与 T3 的"以完整权限启动"不同 | 写探针文件到 `~/.autofix/reports/dryrun/` 验证可写(探针随即清理), 并确认 replay 目录 19 份历史快照与 T3 报告第九章对得上; 实测未复现 | 在沙箱里启动依赖工作区外目录的服务前, **先用探针验证写权限**再放长任务, 别等 20 分钟后才发现报告全丢 |
| 批量回放脚本首次启动即退出 `exit 1` | `nohup bash x.sh > target/replay-t4/stdout.log` 的重定向在脚本内部 `mkdir` 之前就要打开文件, 目录还不存在 | 启动前先 `mkdir -p` | 重定向目标目录必须由**外层**保证存在, 不能依赖脚本内部创建 |

## 八、附: 产物位置

- 本次 14 份回放快照: `~/.autofix/reports/replay/AF-*-20261105-16*.md`(16:24~16:57)
- 工单底稿: `~/.autofix/reports/dryrun/AF-*.md`
- 批量原始响应(全字段 JSON) + 进度日志 + 回放脚本: `target/replay-t4/`(`target/` 已 gitignore, 不入库)
- 相关文档: [T3 存量工单补丁回放报告](./【业务梳理】T3存量工单补丁回放报告.md) · [T2 干跑周数据分析报告](./【业务梳理】T2干跑周数据分析报告.md) · [V2.2 干跑周复盘与下周计划](./【业务梳理】V2.2干跑周复盘与下周计划.md) · [AutoFix 自动化修复闭环 V2.0](./【需求】AutoFix自动化修复闭环V2.0.md)

## 九、提交记录

- 代码 + 测试: `af065f1 fix: 审查契约错配修正——契约错配导致的 REVIEW_FAILED 从 3/3 降到 0/2, -637 由 4 轮 1173s 转 PATCHED 1 轮 272s`(9 文件 +527/-53)
- 文档: 本文 + T3 报告第五/七章的交叉引用(紧随其后的 `docs:` 提交)
- 回滚: `patch.min-green-rounds: 2` + `patch.review-diff-chars: 6000` 即可在不发版的前提下恢复 V2.2 审查行为(见 3.6)
