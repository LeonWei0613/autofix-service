# 【需求】补丁链路人工交付通道与首次端到端 MR

## 一、需求背景

| 字段 | 值 |
|------|------|
| 需求来源 | 内部技术推进（2026-11-10 用户授权：修 remote → 加人工交付端点 → 首次受控 full 跑） |
| 需求背景 | 补丁链路的 ⑤⑥（建分支 / push / 提 MR）**结构上无法用回放验证**，而自然触发要等一条新的合格工单自己冒出来。两者叠加使「第一次真实 push」成为不可控的偶发事件——而它偏偏是整条链路里唯一不可逆的一步。本需求把它变成一次可挑工单、可挑时机的受控执行，并借此完成 autofix 首次端到端交付 |
| 涉及服务 | autofix-service（新增 admin 端点 + PatchReplayService 双通道）；被交付方 cloudonlineapi |
| 涉及数据库表 | 无 DDL。运行时写 SQLite `fix_record` 的 patch 列（`mode`/`branch_name`/`mr_url`/`review_rounds`） |
| 外部依赖 | 阿里云 Codeup OpenAPI（oapi v1，`x-yunxiao-token`）；git over SSH |
| 业务模块 | AutoFix 自动化修复闭环 |
| 负责人 | 魏中元 |
| 开发时间 | 2026-11-10 |

**首次交付结果（本需求的验收物）**：

| 项 | 值 |
|---|---|
| 工单 | AF-20261109-335（cloudonlineapi，病历 PDF 打印患者年龄空值致 `NumberFormatException`） |
| MR | <https://codeup.aliyun.com/6601239ef7d9d879aa573360/xiaoluyy_com/cloudonlineapi/change/310> |
| MR 状态 | `TO_BE_MERGED` · `conflictCheckStatus=NO_CONFLICT` · `allRequirementsPass=true` · ahead 1 / behind 0 |
| 分支 | `fix/AF-20261109-335`（← origin/master）+ `merge/AF-20261109-335`（← origin/b_merge，双基准对齐） |
| 变更 | `DoctorBizServiceImpl.java` 1 文件 +6/-1 |
| 提交作者 | `autofix-bot <autofix@xiaoluyy.local>` |
| 审查 | 第 1 轮 `compile✓ diff-checklist✓ security-scan✓ unit-test✓` PASSED；置信度 high；行号已对上 |
| 耗时 | 361.6 秒（含 LLM 诊断与 mvn 编译门） |

## 二、链路梳理

```
POST /admin/{afNo}/patch-deliver?confirm={afNo}
  → confirm 必须原样等于 afNo（否则拒绝，不进入任何副作用）
  → PatchReplayService.deliver(afNo)         [Channel.DELIVER]
      → 单飞闸门（分钟级动作，禁并发）
      → hydrate：从原报告「错误证据」块重建现场（REPORT_RAW），失败退台账字段合成（LEDGER）
      → backupReport：覆盖前把 reports/{afNo}.md 备份到 reports/backup/
      → CodeContextProvider.build → LLM 诊断 → ReportWriter.write(dryRun=false)
      → PatchFlow.shouldAttempt（**含**灰度白名单）
      → PatchFlow.run(..., pipelineDryRun=false)
          ① 分级（红线即止）② 生成 ③ 应用 ④ 审查四 gate
          ⑤ if (props.dryRun() || pipelineDryRun) → 停（配置仍是唯一权威）
          ⑥ GitBranchOperator.publish：fix 分支 → merge 分支(cherry-pick 自 b_merge) → push 双分支
             MrPublisher.create：Codeup oapi v1 建 MR → MR_CREATED / MR_FALLBACK / API_FAILED
      → ledger.updatePatchInfo（按 af_no 主键精确回写）
      → 快照落 reports/deliver/
```

与既有两条路径的关系：

| 通道 | pipelineDryRun | 白名单 | 写台账 | pattern_case | 诊断卡片 | 交付卡片 | 报告目录 | 快照目录 |
|---|---|---|---|---|---|---|---|---|
| 调度流水线 | = 配置 | 查 | 查（`!dryRun` 才写） | 记 | **推** | 有远端产物时推 | `reports/` | 无 |
| REPLAY（回放） | **恒 true** | **跳过** | 不写 | 不记 | 不推 | 不推（走不到 ⑥） | `reports/dryrun/` | `reports/replay/` |
| **DELIVER** | **false** | **查** | **写** | **记** | 不推 | 有远端产物时推 | `reports/` | `reports/deliver/` |

> 交付卡片一列是 2026-11-11 补的，见七、交付可见性。

## 三、技术方案

### 3.1 改动点清单

| 服务 | 文件/类 | 改动类型 | 说明 |
|------|---------|---------|------|
| autofix-service | `replay/PatchReplayService` | 加通道 | 新增 `enum Channel{REPLAY,DELIVER}` 与 `deliver(afNo)`；`replay()`/`doReplay()` 重构为 `run(afNo,ch)`/`doRun(afNo,t0,ch)`；`ReplayResult` 加 `branchName`/`mrUrl`；新增 `skipReason()`、`backupReport()`；`banner`/`conclusion`/`snapshot` 按通道分流 |
| autofix-service | `admin/AdminController` | 新增接口 | `POST /admin/{afNo}/patch-deliver?confirm={afNo}`，响应含 `patchMode`/`branchName`/`mrUrl`/`boundary` |
| autofix-service | `patch/PatchFlow` | 修标题回退 | 新增 `static diagnosisTitle(LlmDiagnosis)`；`title` 由「只从 pattern 取」改为「pattern 优先，缺失退诊断一句话结论」 |
| autofix-service | `gitops/MrPublisher` | 修标题重复 | `title` 为空时不再拼成 `fix: AF-x (AF-x)`，改为 `fix: AF-x`；空白串同等处理 |
| autofix-service | `application-local.yml` | 演练态配置 | `patch.mode: dry-run → full`，新增 `patch.max-per-run: 0`（隔离调度轮，见 3.4） |
| autofix-service | `PatchReplayServiceTest`（追加） | 新增测试 | 11 → 16 例：DELIVER 传 `pipelineDryRun=false` 且回写台账、白名单拦截、`mode=off` 一票否决、报告落真实目录且备份原文、REPLAY 台账只读回归 |
| autofix-service | `PatchFlowOutcomeMappingTest`（追加） | 新增测试 | +5 例：标题优先 summary、退 rootCause 首句、超长截断加省略号、压平换行、两者皆空返回 null |
| autofix-service | `MrPublisherTest`（追加） | 新增测试 | 4 → 7 例：标题缺失不重复工单号、有标题时的完整格式、空白串等同缺失 |

### 3.2 接口设计

```
接口名称：人工触发单工单真实交付
请求方式：POST
请求路径：/admin/{afNo}/patch-deliver?confirm={afNo}
参数说明：
  afNo    路径参数，台账工单号
  confirm 必填，必须原样等于 afNo；不匹配则拒绝且不产生任何副作用
响应关键字段：
  patchMode   执行时的 patch.mode（回答"这次到底会不会碰远端"）
  outcome     MR_CREATED / MR_FALLBACK / PATCHED / REVIEW_FAILED / REDLINE /
              INFRA_FAILED / ABORTED / SKIPPED / NOT_ELIGIBLE / REFUSED / BUSY / NOT_FOUND / ERROR
  branchName  merge/AF-xxx（优先）或 fix/AF-xxx
  mrUrl       MR 深链（可点合并）
  boundary    本次实际做了/没做什么的自述（含合并后闭环台账的提示）
```

### 3.3 数据库变更

无 DDL。写入既有列：`fix_record.mode` / `branch_name` / `mr_url` / `review_rounds`，
经 `FixRecordStore.updatePatchInfo(afNo, ...)`——该方法按 **`af_no` 主键**定位，
不受 `markStatus` 只认同指纹 `MAX(rowid)` 的限制，因此能精确落到被触发的那一条工单。

### 3.4 关键设计决策

**决策 1：不绕过 `patch.mode`，DELIVER 只解除「必须等新事件」这一个限制。**
`PatchFlow:166` 的判据是 `props.getPatch().dryRun() || pipelineDryRun`。DELIVER 只把
`pipelineDryRun` 传 `false`，配置那一半原样保留。于是 `mode=dry-run` 时 DELIVER 同样停在 ⑤，
响应里明说「要真交付先把 mode 配成 full」。**配置始终是唯一权威**，端点不成为绕过它的后门。

**决策 2：用 `max-per-run: 0` 把调度轮彻底挡在远端之外，而不是靠"运气好没撞上"。**
`maxPerRun` 只在 `AutoFixPipeline:116` 被读取，`tryPatch` 见 `<= 0` 即早退；而 `deliver()`
直接调 `patchFlow.run()`，不看这个预算。于是 `mode=full` + `max-per-run=0` 的组合语义是
**「只有人工显式触发才能碰远端」**。实测验证：翻 full 后的启动轮恰好处理了一条
`诊断=high` 的合格工单（AF-20261110-451），结果 worktree 创建 0 次、push/MR 0 次、
轮次汇总里连 `patch={}` 块都没有。没有这一条，翻 full 就等于把不可逆动作交给定时器。

**决策 3：`confirm` 要求原样回传 afNo，而不是 `?force=true`。**
误触的代价是一个真实分支 + 一个真实 MR（还需人工去平台关闭）。要求把工单号再打一遍，
让"手滑"与"有意"在输入上就有区别。负向已实测：不带 confirm、confirm 写错，均被拒且零副作用。

**决策 4：DELIVER 必须过灰度白名单，REPLAY 刻意不过——两者相反才对。**
`include-services` 管的是「哪些服务允许**真实交付**」。回放是验证动作，拿交付闸门去限制它，
会把台账里最大的样本池白白挡在外面；而 DELIVER 是真实交付，跳过白名单就等于绕过灰度。
准入分别用 `shouldAttempt`（含白名单）与 `shouldReplay`（不含）。

**决策 5：覆盖 `reports/{afNo}.md` 前先备份。**
DELIVER 与流水线共用报告路径，`ReportWriter.write` 是覆盖写；而那份文件同时是 REPLAY 的
**证据来源**（`hydrate` 从它的「错误证据」块重建现场）。不备份 = 一次交付就永久换掉这条工单的
历史证据，将来再想对比就没有基线。备份失败只 WARN 不阻断（新报告同样带证据块，不是唯一副本）。
实测产物：`~/.autofix/reports/backup/AF-20261109-335-20261110-180712.md`（22962 字节）。

**决策 6：标题回退到诊断的一句话结论，与 `CardBuilder` 同口径。**
`title` 原本只从 pattern 取，而模式命中是少数情况。首次交付的 AF-20261109-335 就是「模式命中: 无」，
于是 MR 标题退化成 `fix: AF-20261109-335 (AF-20261109-335)`（工单号重复）、commit 退化成
`fix: 自动修复 (AF-20261109-335)`。**半自动闭环里人是最后一道闸，标题读不出改了什么，
等于给这道闸凭空加成本**（评审必须去翻报告）。改为 `summary` 优先（prompt 里定义为
「一句话结论，30 字内」）、缺失退 `rootCause` 首句、超 60 字符截断并加省略号、换行压平
（git 只取首行作 subject）。

### 3.5 上线步骤（本次实际执行顺序）

1. 修 `cloudframeworkapi` 的 remote：HTTPS → SSH（回滚 URL：
   `https://codeup.aliyun.com/6601239ef7d9d879aa573360/xiaoluyy_com/cloudframeworkapi.git`）。
   四个云仓库全部实测 `git push --dry-run` rc=0、`* [new branch]`，`allowPush:false` 顾虑排除
2. 停服 → `mvn test` **213 全绿**（200 → 213）
3. `application-local.yml`：`mode: full` + `max-per-run: 0`
4. 带 `--autofix.schedule.fixed-delay-ms=86400000` 重启，制造无并发窗口
5. **先验隔离再动手**：等启动轮跑完，确认 worktree/push/MR 计数均为 0
6. 负向验证 confirm 闸门（不带、写错各一次，均被拒且零副作用）
7. 执行 `POST /admin/AF-20261109-335/patch-deliver?confirm=AF-20261109-335`
8. 三层独立验证：git 远端分支与 diff、Codeup OpenAPI 回查 MR 状态、台账与报告落盘
9. 恢复正常调度重启（去掉 fixed-delay 覆盖）

### 3.6 回滚方案

| 层级 | 动作 |
|---|---|
| 撤销本次 MR | 平台上关闭 MR 310；`git push origin --delete merge/AF-20261109-335 fix/AF-20261109-335` |
| 关闭交付能力 | `application-local.yml` 的 `patch.mode` 改回 `dry-run`（DELIVER 随即停在 ⑤） |
| 彻底禁用 | `patch.mode: off`（一票否决，两个通道都 REFUSED） |
| 代码回滚 | revert 本次提交；端点消失，`replay()` 行为逐字未变（REPLAY 文案与断言全部保留） |
| 台账 | `updatePatchInfo` 的字段可空、走 COALESCE，重跑不会冲掉既有值 |

## 四、验证

### 4.1 三层独立验证（不只信接口响应）

**git 层**（`git ls-remote` + `merge-base`）：

| 检查项 | 结果 |
|---|---|
| 远端分支存在 | `fix/AF-20261109-335`(73610870)、`merge/AF-20261109-335`(30bf722) |
| 双基准对齐 | `origin/b_merge`(6cbe015) **是** merge 分支的祖先 |
| 实际改动 | `DoctorBizServiceImpl.java` 1 文件 +6/-1，与响应 `radius="1 文件, +6 行"` 一致 |
| 提交作者 | `autofix-bot <autofix@xiaoluyy.local>`（产出归属清晰，非个人账号） |

**平台层**（Codeup OpenAPI 回查 change 310）：`status=TO_BE_MERGED`、
`conflictCheckStatus=NO_CONFLICT`、`allRequirementsPass=true`、`ahead=1/behind=0`、
`supportMergeFastForwardOnly=true`、`checkList=[MERGE_CONFLICT_CHECK: pass=true]`、
`reviewers=[]`。**即：MR 此刻就是可点合并状态**（满足「平台上有可点合并的 MR」这一完成判据）。

**本地层**：台账 `mode=SEMI`、`branch_name=merge/AF-20261109-335`、`mr_url=…/change/310`、
`review_rounds=1`；报告 `## 补丁审查(PASSED, 1 轮)` + `结果: MR_CREATED — MR 已挂 b_merge`；
快照 `reports/deliver/AF-20261109-335-20261110-180758.md`；备份 `reports/backup/…-180712.md`。

### 4.2 单测 200 → 213 全绿

新增 13 例：DELIVER 通道 5 例、标题回退 5 例、MR 标题 3 例。其中两条值得单说：

- `replayStillNeverWritesLedgerAfterDeliverWasAdded`：**回归防护**。加 DELIVER 时最容易顺手
  把 REPLAY 的「台账只读」边界一起改掉；这条测试故意把 `shouldAttempt` 也放行，
  证明回放走的是 `shouldReplay` 那条路、与白名单无关，且 `verifyNoMoreInteractions(ledger)` 成立。
- `titleTruncatesOverlongTextWithEllipsis`：断言长度恰为 61 且以 `…` 结尾。
  `GitBranchOperator` 的硬截到 60 字符会把词切一半且不留痕迹，看不出"标题被截过"。

## 五、问题记录

**问题 1：我写的边界声明"说一套、台账里是另一套"**
- 现象：DELIVER 的报告与响应里写「已记 pattern_case」，但 `select count(*) from pattern_case` = **0**
- 根因：`PatchFlow.recordCase` 以 **pattern 为键**，本次「模式命中: 无」→ 无处可记。
  而我在文案里把"会记"写成了"已记"，且没区分有无模式命中
- 解决：文案改成按 `pattern.isPresent()` 分支——有命中写「已记 pattern_case」，
  无命中写「(本次无模式命中, 故未记 pattern_case)」；`AdminController` 的 boundary 同步改成
  「pattern_case 仅在有模式命中时记录」
- 以后怎么避免：**自述性文案里的每个"已完成"都要能被一条查询证伪**。
  本次是靠顺手查了一次 `count(*)` 才发现的；如果不查，报告就会长期声称一件没发生的事——
  这正是本项目一路在治的「归因错位」，只不过这次是我自己新写的代码在制造它

**问题 2：MR 标题信息量为零（`fix: AF-20261109-335 (AF-20261109-335)`）**
- 现象：工单号在标题里出现两次，评审看不出这条 MR 改了什么
- 根因：`title` 只从 `pattern.map(Pattern::title)` 取，无模式命中即 null；
  `MrPublisher` 又用 `title == null ? afNo : title` 兜底，于是 afNo 被拼了两遍
- 解决：见 3.4 决策 6（`diagnosisTitle` 回退 + `MrPublisher` 去重）
- 遗留：**MR 310 的标题未改**。它是既成事实，改标题需要对真实 MR 发 PUT/PATCH，
  而我不确定该接口是否会连带清掉 description 等字段——为一个观感问题去动一个已可合并的 MR
  不划算。评审时可在平台上手工改名；后续新建的 MR 自动带正确标题

**问题 3：停服时打断了一个正在跑的调度轮**
- 现象：`kill` 后 8 秒进程仍在，日志出现 `LLM 调用失败: null` + `java.lang.InterruptedException`
- 根因：我在 17:41 那轮**正在调 LLM** 时停了服；此前几次重启都先看了「最近活动」，这次只查了进程列表
- 影响：该轮未完成（无「本轮完成」汇总），窗口游标未推进 → 下个窗口会重新覆盖这段时间，无数据丢失；
  `.autofix-wt` 为空，无孤儿 worktree（B4 的路径隔离与 prune 兜住了）
- 以后怎么避免：**停服前必须先看日志最后一条的时间戳与内容**，确认没有进行中的轮次；
  那条 `InterruptedException` 是关闭动作的副产物，不要误当成新缺陷去排查

**问题 4：又一次用 unicode 转义写中文写错字（本周期第 5 次）**
- 现象：把注释里的「这一**栏**」（U+680F）写成「这一**栗**」（U+6817）
- 根因与规避：见《【Bug修复】多模块仓库编译门失效与审查归因错位》问题 5 与
  《【优化】诊断预算闸门与信号源扩容》问题记录 3。本次同样是被机械扫描当场抓到
- 值得补充的一点：这次错的是**我自己刚写的注释**，不是引用外部文本——
  说明"引用时才需要核对"这个心智模型是错的，**输出汉字这个动作本身**就是风险点

## 六、遗留待办

| # | 事项 | 说明 |
|---|------|------|
| 1 | `reviewers=[]`，MR 未指派评审人 | 本次 MR 310 无评审人。若团队规则要求评审后才能合并，需在 `MrPublisher` 的 body 里补 `reviewers` 字段（Codeup oapi 支持），或约定由人工在平台上指派。**未动**：需先确认团队规范 |
| 2 | `patch.mode=full` + `max-per-run=0` 是演练态，需决定常态化口径 | 当前语义是「只有人工触发才能碰远端」。三个选项：① 保持现状（人工闸门，最稳）；② `max-per-run: 1` 让调度轮自主交付（真自动，但首次自主 push 无人盯着）；③ 回到 `dry-run`。配置注释里已写明「演练结束后必须重新决定这两个值」 |
| 3 | commit subject 仍可能退化成「自动修复」 | `GitBranchOperator:50` 在 title 为 null 时用「自动修复」。有了 `diagnosisTitle` 后触发概率大幅降低（需 summary 与 rootCause 同时为空），但未彻底消除。可考虑退到异常类型 + 类简名 |
| 4 | 交付前的「补丁是否仍适用于当前 master」无独立闸门 | 本次基线 `origin/master@9209e22`（10-19）与执行时的最新 master 已差 13 个提交。`ensure()` 会重新 fetch 取当前 master，且 `git apply` 失败会 ABORTED，所以不会推错东西；但**四 gate 是在新基线上重跑的**，报告里的审查结论对应的就是新基线，这一点报告未显式声明 |
| 5 | DELIVER 未做「同一工单重复交付」的防护 | 对同一 afNo 连调两次会尝试建同名分支 → `git switch -c` 失败 → 返回 `fix 分支创建失败`。语义上能挡住，但报错不友好，也没提示"这条已经交付过、MR 在哪"。可先查台账 `mr_url` 非空则直接返回既有 MR |
| 6 | `unit-test✓` 仍是空过 | 本次四 gate 里的 `unit-test✓` 依旧是「找不到对应测试类 → passWithNote → 渲染成 ✓」，`mvn test` 未被调用。见《【Bug修复】多模块仓库编译门失效与审查归因错位》遗留待办 5。**在 full 模式下这条的可信度问题被放大了**：它现在是 MR 审查证据链的一部分 |
| 7 | 交付卡片未在真实钉钉上渲染过 | 见 7.4。卡片文本已逐字断言、`fit()` 长度已验，但**钉钉客户端的实际排版效果未确认**（钉钉 markdown 对 `>` 引用嵌套、代码块、加粗的支持与标准 markdown 有差异，而这类差异不报错、只是渲染错乱）。下一次真实交付时必须回看群里那张卡片；若渲染异常，参考 `DingMarkdown` 里已沉淀的约束 |
| 8 | 交付卡片无频率上限 | 一次只推一张、且只在产生远端产物时推，正常情况下不会刷屏。但若将来把 `max-per-run` 调大且某轮集中产生多个 MR，会连着推多张。可考虑按轮聚合（与日报同机制），但**现阶段不值得做**：白名单内能过红线的样本本来就极少 |
| 9 | ~~诊断上下文缺少同 logId 的请求参数~~ **已修（2026-11-16）** | 已实现并实测。`RequestContextFetcher` 按 logId 反查同请求的 `[begin]` 行，把 requestUri + requestParam + **执行时间线**一并喂给 LLM，并同步渲染进报告（人可审计）。实测效果（同工单、同模型、唯一变量是本特性）：根因从「patientAge 为 null」翻转为「入口未校验 orderId 为空串」、置信度 medium→high、修复位置从 `DoctorBizServiceImpl` 深处移到 `DoctorController` 入口层——**与人工排查后提交的 MR 311 同一层**。成本实测每条 166~420ms（相对 LLM 诊断的几十秒可忽）。反查写法有三个坑已写进代码注释（logId 要用完整裸串、必须 `oldest_first=true`、入参要从未截断原文提取）。详见《【需求】linglu MCP 接入与诊断请求上下文补查》 |
| 10 | 治理率的语义应改口径 | 八章证明：一条修在症状上的补丁也能走完全部闭环并被计入 `resolved`。在补上「诊断是否正确」这一层校验之前，`治理率` 只能读作「**闭环走通率**」，不能读作「问题解决率」。日报与对外汇报的用词需同步，否则会高估成效。**2026-11-16 进展**：待办 9 落地后诊断准确性有实质提升（上述对照实验），但本条**仍未结案**：系统依旧无法自动判定诊断是否正确，只是错误率降低了，口径不能改 |

## 七、交付可见性（2026-11-11 补）

### 7.1 起因：一个被遗漏的缺口

用户问：「自动修复了某个 bug，我们的推送消息会有所体现吧」。查代码后的答案是**不会**，三重证据：

1. **时序上不可能**：`AutoFixPipeline:403` 构造卡片 → `:417` 推送 → `:425` 才跑补丁链路。
   卡片构造时补丁结果还不存在（这个顺序本身是对的，注释写明「推送不可逆必须先发生」）
2. **`CardBuilder.build` 的签名里根本没有 `PatchFlowResult`**：六个参数，拿不到数据。
   卡片里唯一出现的 `patch` 是 LLM 建议方案里的**未验证片段**（截断 300 字），与真实交付物无关
3. **日报也没有补丁维度**：`DigestService` 里 grep `mr|MR|branch|分支|patch|补丁` **零命中**，
   `FixRecordStore.Stats` 也没有 `patched`/`mrCreated` 字段

后果（四条，都不是假设）：

- **重复劳动**：群里的人看到卡片 =「有个 bug + 诊断 + 标记命令」，不知道系统已经产出了可合并的 MR
- **MR 静默烂掉**：MR 310 当时就处于这个状态——建好了、可合并，但没有任何通知触达团队
- **闭环断裂**：合完需人工调 `/merged`，而**没人知道要调**（没推送提过）→ 台账永远 OPEN →
  复现时继续提醒 → 变成幽灵单，与《【优化】…》待办 7 的 `markStatus` 问题叠加
- **日报数字永远不降**：它一直被算进「待处理」

### 7.2 A：交付卡片

新增 `card/DeliveryNotifier`，**在 `PatchFlow` 的 ⑥ 里调用**。

| 设计点 | 选择 | 理由 |
|---|---|---|
| 放哪一层 | `PatchFlow` ⑥ | 那里是远端产物诞生的**唯一地点**，调度轮与人工交付两条路都经过，谁也不可能漏推；回放通道 `pipelineDryRun=true` 走不到 ⑥，天然不推 |
| 为何不放两个调用方 | 否决 | 除了重复代码，还会逼 `PatchReplayService` 持有卡片协作者（它有一条测试专门钉住“不持有”） |
| 推哪些 outcome | 仅 `MR_CREATED` / `MR_FALLBACK` | 判据是「远端是否留下了需要人接手的东西」。`PATCHED`（dry-run 产物）没任何待办，推了就是噪声；四种失败态也不推（诊断卡片已发过，失败面由日报聚合） |
| 通知失败 | 只记日志，**不抛异常** | 此时分支/MR 已在远端，抛异常会让 outcome 与远端真实状态不一致，排查时更难对账 |
| 钉钉标题 | 新增 `send(markdown, title)` 重载，交付卡用「AutoFix 交付」 | 沿用「AutoFix 诊断」会让通知与内容不符，人按诊断卡的心智模型看完就划走 |
| `Delivery` 用 record 而不直接收 `PatchFlowResult` | 避免 `card` 包反向依赖 `patch` 包（而 PatchFlow 又依赖本类）形成包级循环 |

卡片内容：首行就说清「要不要你动手」→ 服务/修复标题/变更半径/审查轮数/分支 →
**「需要你做的」两步**（合 MR；合完回填台账）→ 报告路径。
其中回填命令 **必须带 `by` 参数**：`/merged` 的 `by` 是 `@RequestParam` 必填，
少写会 400，而人看到 400 通常就放弃了——闭环就断在最后一步。MR 链接**不过 `escape()`**
（它会把 `[]` 换成中文括号，链接必须逐字保真才能复制）。

### 7.3 C：日报加补丁维度

- **`FixRecordStore.pendingDeliveries()`**：查 `merged_by IS NULL` 且（`mr_url` 或 `branch_name` 非空）的工单。
  三个关键取舍：
  - 不能从 `currentSnapshot()` 推：`FixRecord` 里根本没有 `mr_url`/`branch_name`（那两列只在
    `updatePatchInfo`/`markMerged` 路径上读写）
  - **不按指纹去重**（与 `currentSnapshot` 相反）：`updatePatchInfo` 是按 `af_no` 主键写的，
    分支/MR 属于具体那一行；按 `MAX(rowid)` 取会把旧行上的 MR 信息遮掉
  - 过滤用 `merged_by IS NULL` 而不是 `resolve_status`：`markMerged` 按 `af_no` 写而
    `markStatus` 按指纹 `MAX(rowid)` 写，两者可能落在不同行上，`merged_by` 才是权威字段
- **分节放在所有分节最前**：其余分节都是“系统发现了问题，等人去看”，只有这一节是
  “系统已经把活干完了，只差人点一下”。附带好处：`DingMarkdown.fit()` 从**尾部**截断，
  而日报已接近 5500 字上限（实测 5191），排在前面的本节不会被截掉
- **有待交付时绝不跳过日报**：`send-when-empty=false` 的静默判断加了 `deliveries.isEmpty()` 前置——
  为了让日报“安静”而把待合并的 MR 吞掉，恰恰是 MR 静默烂掉的原因
- **`MR_FALLBACK` 用加粗文案单独标出**：它需要人做的事更多（要先去仓库手工建 MR），
  排一个格式会让读者以为点链接就行
- **时长按量级递降选单位**（分钟/小时/天）：统一用天时整数除法会把“挂了 21 小时”渲染成
  “已挂 0 天”，看上去像刚刚才建的——而这个字段的作用恰恰是传达紧迫度

### 7.4 验证

- 单测 213 → **228** 全绿（+15）：`DeliveryNotifierTest` 12 例（outcome 门控表驱动、
  卡片内容、`by` 参数存在、链接不被转义、独立标题、推送失败/抛异常均不影响交付、超长截断）
  + `PatchFlowOutcomeMappingTest` 3 例（MR_CREATED 通知内容、MR_FALLBACK 也通知、dry-run 不通知）
- **C 已用真实数据端到端验证**（`/admin/digest/preview` 只渲染不推送）：
  总览行出现「🔀 补丁已交付待人工接手 1 个」，分节列出 `AF-20261109-335 · cloudonlineapi ·
  MR 待合并 · 审查 1 轮 · 已挂 21 小时` + MR 链接原文 + 带 `by` 的回填命令。
  时长与 sqlite 核算一致（`strftime('%s','now')-updated_at` = 21.64 小时）
- **A 尚未真实发过钉钉**：交付卡片只能在一次真实交付中验证渲染效果（重跑 335 会因
  `fix/AF-20261109-335` 分支已存在而在 `git switch -c` 就失败，还会制造垃圾分支）。
  目前覆盖仅到单测层面（卡片文本逐字断言 + 门控 + 异常兜底），**钉钉端的实际渲染效果待下次交付确认**

### 7.5 本轮问题记录

1. **我先前「没有测试走到 ⑥」的判断是错的**。我只查了 `PatchFlowOutcomeMappingTest`
   就下了结论，而 `PatchFlowDryRunBoundaryTest` 里的 `fullModeWithoutDryRunFlagDoesReachRemote`
   一直就在走 ⑥。后果是新增的 `reportWriter.reportDir()` 调用没 stub，`mvn test` 报 NPE。
   **教训：说“没有 X”之前必须全库 grep，查一个文件不算查**
2. **漏 import 导致编译失败**：给 `PatchFlowDryRunBoundaryTest` 加了 `DeliveryNotifier` 字段与
   构造参数，却忘了加 import。靠先查再编译才发现，否则又是一轮白跑的 `mvn test`
3. **又两次用 unicode 转义写错汉字**：「协作者」写成繁体「協作者」、「牵扯」写成繁体「牽扯」。
   这是本周期第 6/7 次同类错误，且**繁体字是新的失效模式**（以前是形近字/码点相邻）。
   已把繁体字表加入机械扫描（整个代码库都是简体中文，任何繁体字都可疑）
4. **为了用掉一个 import 而硬凑了一个测试**（`matcherImportIsUsed`），自查后删除。
   测试的存在理由只能是钉住行为，不能是满足编译器

## 八、首次交付复盘：补丁通过了全部门禁，却没修好那个问题（2026-11-12）

MR 310 合并、台账闭环之后回查生产日志，发现**这条补丁修的是症状，不是根因**。
这是 autofix 目前最重要的一条反面证据。

### 8.1 事实

原始 ERROR 只有 `logger.error("e -> ", e)` 加堆栈，**不含任何业务参数**，所以报告与台账里
都查不到 orderId。靠 ERROR 行里的 logId `00044-172.16.1.249_0cb0db6c-…` 回到 SLS，
在同窗口的 `RequestFilter:41` 里找到了那条请求：

    [begin]requestMethod:GET,requestUri:/doctor/printMedicalRecord,requestParam:{"orderId":[""]}

**orderId 是空字符串**。链路是：

    getMedicalRecordNew("", …) → new MedicalRecordVO()（空对象）
      → if (isNotBlank(orderId)) { … }   // 空串 → 整块跳过
      → return 全字段为 null 的空 VO（而不是返回 null）
    → printPDFSheet 继续组装 data → Integer.parseInt(null) → NumberFormatException

真实根因是**入参为空**，而诊断报告写的是「patientAge 为 null/缺失」——
把一个请求参数问题判成了数据字段问题。

### 8.2 补丁放行后会发生什么

`medical_record1.ftl` 的 15 处 `${}` 全是裸引用（无 `!` 默认值），`cfg` 只设了
TemplateLoader 与 DefaultEncoding（无 `classicCompatible`、无 `TemplateExceptionHandler`），
FreeMarker 默认对 null 引用抛 `InvalidReferenceException`。模板字段顺序是
`${hospitalName}`(154，恒非空) → `${patientName}`(159，null) → … → `${age}`(169)。

即：给 age 加了 try/catch 之后，流程会在 **159 行**就失败，根本走不到 169 行的 age。
用户侧仍然打印失败，只是错误码从「参数错误」变成「数据不存在」，
而异常类型与位置都变了 → **指纹改变 → 同一个问题会被当成新问题重新立单**。

### 8.3 为什么四道门禁全绿却没拦住

| 门禁 | 它实际验的是什么 | 为何没拦住 |
|---|---|---|
| compile | 能否编译 | 补丁语法正确，与本问题无关 |
| security-scan | 有无安全问题 | 无关 |
| unit-test | 有无对应测试类 | **空过**（无对应测试类，`mvn test` 从未被调用） |
| diff-checklist | 补丁是否符合诊断的四要素 | 诊断说「patientAge 为 null」，补丁就给 patientAge 加兜底——**两者完全自洽** |

结论：**闸门验的是「补丁是否符合诊断」，不是「诊断是否符合事实」**。
诊断一旦错了，后面每一道闸门都在为一个错的前提提供背书，而且背得越绿越可信。

### 8.4 处置

- 人工提交 **MR 311**（`merge-fix-20261112` → `b_merge`）修上游：Controller 拦空 orderId、
  Service 拦空 VO，两处都用 **WARN 而非 ERROR**（SLS 拉取查的是 `" ERROR "`，改 WARN 后
  这个噪音源从根上消失，不会再反复立单），且 WARN 带上 orderId/organId——
  原来的 ERROR 零业务参数，正是本次要靠 logId 回 SLS 才能定位的原因
- MR 310 的年龄加固**保留**（用户 2026-11-12 决定：防御性编程，不影响正常逻辑）。
  它在这条路径上确实冗余，但万一将来有别的路径让 patientAge 变成脏数据
  （例如 `getAgeFromBirthDay` 返回 null 时 `String.valueOf` 会得到字符串 `"null"`，
  parseInt 照样炸），它还能兜住
- 结构性改进记为遗留待办 9（诊断上下文补请求参数）与 10（治理率改口径）

### 8.5 这条经验对 autofix 的意义

它不是「补丁写错了」，而是**系统在自己的能力边界内每一步都做对了，却得出了一个没用的结果**。
四 gate 全绿 + PASSED + 人工合并 + 台账 RESOLVED + 治理率首次非零——
所有指标都在说成功，而线上问题一个都没少。

**指标全绿不等于问题被解决。** 而且本次是靠人工回查 SLS 才发现的——
系统自己没有任何一个环节会去质疑诊断本身。

## 九、附：产物位置

| 产物 | 路径 |
|---|---|
| MR | <https://codeup.aliyun.com/6601239ef7d9d879aa573360/xiaoluyy_com/cloudonlineapi/change/310> |
| 交付响应 JSON | `target/deliver-335.json` |
| 交付快照报告 | `~/.autofix/reports/deliver/AF-20261109-335-20261110-180758.md` |
| 覆盖前的原报告备份 | `~/.autofix/reports/backup/AF-20261109-335-20261110-180712.md` |
| 交付后的工单报告 | `~/.autofix/reports/AF-20261109-335.md` |
| 演练期服务日志 | `logs/autofix-20261110-fulldril.log`（含隔离验证：启动轮零远端动作） |
| 演练后服务日志 | `logs/autofix-20261110-afterdrill.log` |
| 交付可见性（七章）验证日志 | `logs/autofix-20261111-deliverycard.log`；日报预览走 `GET /admin/digest/preview`（只渲染不推送） |
| 相关提交 | 见 `git log`：本次改动（端点 + 双通道 + 标题修复 + 测试）与其前置的 `34b3307`/`c9755f6` |
| MR 310 后续人工修复 | cloudonlineapi **MR 311**（`merge-fix-20261112` → `b_merge`，修空 orderId 真因）；生产发布分支 `fix/20261112-print-medical-record-blank-orderid`（基于 master，`617ea71`）。取证依据：SLS `prod-xiaolu-logback/cloudonlineapi`，2026-11-09 15:53:00，logId `00044-172.16.1.249_0cb0db6c-2938-4aa0-af12-d99230d01ff6` |
