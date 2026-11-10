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

| 通道 | pipelineDryRun | 白名单 | 写台账 | pattern_case | 报告目录 | 快照目录 |
|---|---|---|---|---|---|---|
| 调度流水线 | = 配置 | 查 | 查（`!dryRun` 才写） | 记 | `reports/` | 无 |
| REPLAY（回放） | **恒 true** | **跳过** | 不写 | 不记 | `reports/dryrun/` | `reports/replay/` |
| **DELIVER（本次新增）** | **false** | **查** | **写** | **记** | `reports/` | `reports/deliver/` |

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

## 七、附：产物位置

| 产物 | 路径 |
|---|---|
| MR | <https://codeup.aliyun.com/6601239ef7d9d879aa573360/xiaoluyy_com/cloudonlineapi/change/310> |
| 交付响应 JSON | `target/deliver-335.json` |
| 交付快照报告 | `~/.autofix/reports/deliver/AF-20261109-335-20261110-180758.md` |
| 覆盖前的原报告备份 | `~/.autofix/reports/backup/AF-20261109-335-20261110-180712.md` |
| 交付后的工单报告 | `~/.autofix/reports/AF-20261109-335.md` |
| 演练期服务日志 | `logs/autofix-20261110-fulldril.log`（含隔离验证：启动轮零远端动作） |
| 演练后服务日志 | `logs/autofix-20261110-afterdrill.log` |
| 相关提交 | 见 `git log`：本次改动（端点 + 双通道 + 标题修复 + 测试）与其前置的 `34b3307`/`c9755f6` |
