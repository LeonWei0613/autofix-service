# 【Bug修复】多模块仓库编译门失效与审查归因错位

## 一、需求背景

| 字段 | 值 |
|------|------|
| 需求来源 | 内部技术梳理（2026-11-06 接入 chat-service 后首次回放暴露） |
| 需求背景 | 编译门禁固定在 worktree 根目录跑 `mvn compile`，而多模块仓库根目录没有 pom.xml，导致所有 `xxx-service` 风格仓库的补丁 100% 编译失败；该失败还被误归因成"LLM 无法修订"，把人引向补丁而不是工具链 |
| 涉及服务 | autofix-service |
| 涉及数据库表 | 无（`pattern_case` 写入语义有变更，见 3.4 决策 4） |
| 外部依赖 | 无新增 |
| 负责人 | 魏中元 |
| 开发时间 | 2026-11-06 |

**为什么这个缺陷此前从未暴露**：`patch.include-services` 在 2026-11-06 之前的全部成员
（cloudonlineapi / cloudmanageapi / cloudframeworkapi / cloudreportapi）恰好都是**单模块仓库**，
根目录都有 pom.xml。一旦按扩容计划把信号源接到 `chat-service` / `order-service` / `data-service`
这类三模块布局的仓库，编译门必然失效——**不修此门，扩多少信号源都产不出 MR**。

## 二、链路梳理

审查链路（`ReviewPipeline`）单轮跑 4 个 gate，任一 gate 的判定驱动状态机推进或终止：

```
补丁生成 → git apply --check → worktree apply
                                     ↓
                          ┌─── ReviewPipeline 多轮 ───┐
                          │  compile                  │ ← 本次修复点
                          │  unit-test                │ ← 同一个坑，此前未撞上
                          │  diff-checklist           │
                          │  security-scan            │
                          └───────────────────────────┘
                                     ↓
              全绿+high → PASSED → (dry-run 止 / full 建分支提 MR)
              redline   → REDLINE      立即终止，转人工判该不该修
              fail      → 修订轮        findings 喂回 LLM 要新 diff
              infra     → INFRA_FAILED  立即终止，转人工修工具链（本次新增）
```

**误归因的完整因果链**（2026-11-06 14:22 AF-20261106-425 回放实测）：

1. `CompileGate` 在 worktree 根跑 `mvn -q compile`
2. chat_service 是多模块仓库，根目录无 pom → maven 报 `there is no POM in this directory`
3. 该报错按 `fail` 处理，findings 喂进修订轮要求 LLM 出 diff
4. 环境问题改不出 diff，LLM 返回空
5. `ReviewPipeline` 把"LLM 返回空"记成 **"LLM 拒绝/无法修订(发现不可自动修复)"**
6. 人看到这条结论去查补丁，而实际该修的是工具链

**历史台账里的化石证据**：38 份回放快照按判定归类，14:22 那次 AF-425 正落在
「LLM 拒绝/无法修订」这一档（`AF-20261106-425-20261106-142230.md`），
而其证据链写的是 `compile✗ diff-checklist✓ security-scan✓ unit-test✓`。
归因与证据自相矛盾，正是本次要消除的。

附带发现：那一轮的 `unit-test✓` 是**空过**——`UnitTestGate.findTestClasses` 返回空即
提前 `passWithNote` 返回，`mvn test` 根本没被调用。它同样在 worktree 根跑 mvn，
是同一个坑，只是被这个提前返回挡住了才没撞上。

## 三、技术方案

### 3.1 改动点清单

| 服务 | 文件/类 | 改动类型 | 说明 |
|------|---------|---------|------|
| autofix-service | `review/GateResult` | 加第四态 | record 加 `boolean infra` 组件 + `infra(String)` 工厂；既有 5 个工厂全部补传 `false` |
| autofix-service | `review/RoundResult` | 新增方法 | `anyInfra()`、`firstInfraFinding()`；`summary()` 的符号抽成 `public static symbol(GateResult)`，infra 用 `⚙` |
| autofix-service | `review/ReviewPipeline` | 加终止条件 | `ReviewStatus` 加 `INFRA_FAILED`；`anyInfra()` 命中即终止，**不进修订轮** |
| autofix-service | `review/CompileGate` | 核心修复 | 新增 `resolveMavenTarget(worktree, patchText)`；改用 `mvn -q -f <pom> compile`；`notExecuted()` 走 infra |
| autofix-service | `review/UnitTestGate` | 同步修复 | 复用 `CompileGate.resolveMavenTarget`，改用 `-f <pom>`；`notExecuted()` 走 infra |
| autofix-service | `common/ProcessRunner` | 加语义 | `Out.notExecuted()`（exit<0）；`-2`/`-3` 提为 `EXIT_INTERRUPTED`/`EXIT_LAUNCH_FAILED` 常量 |
| autofix-service | `patch/PatchFlow` | 修死三元 | 原 `REDLINE ? "REVIEW_FAILED" : "REVIEW_FAILED"` 改为穷尽 switch `outcomeOf()`；infra 不记 `REJECTED` |
| autofix-service | `pipeline/AutoFixPipeline` | 加计数 | `infraFailed` 独立计数，进 summary 的 `patch` 块 |
| autofix-service | `admin/AdminController` | 加渲染 | `/admin/{afNo}/review` 响应加 `anyInfra`；infra 单独给 hint；符号改用 `RoundResult.symbol` |

### 3.2 接口设计

无新增接口。`POST /admin/{afNo}/review` 响应体新增字段：

```
anyInfra : boolean   // 是否有 gate 判据失效
hint     : String    // anyInfra=true 时改为"先修工具链再重验, 不要按补丁失败处理"
```

工单报告的轮次摘要新增符号 `⚙`（判据失效），与 `✗`（补丁失败）视觉区分。

### 3.3 数据库变更

无。`pattern_case` 表结构不变，但**写入语义收窄**：环境故障不再写 `REJECTED`（见 3.4 决策 4）。

### 3.4 关键设计决策

**决策 1：为什么加第四态而不是复用 redline**
两者都"立即终止转人工"，但接手人与动作完全不同：redline 找安全负责人判"该不该修"，
infra 找工具链负责人判"环境为什么坏了"。合并会让报告无法回答"这条为什么没过"。

**决策 2：为什么 infra 不进修订轮**
修订的输入是 findings，输出要求是 diff。环境问题（没有 pom、mvn 超时）不存在对应的 diff，
LLM 只能返回空——白烧一轮 token，且返回值会被记成"发现不可自动修复"，制造第二次误导。
故与 redline 同样立即终止。

**决策 3：为什么 infra 检查放在 redline 之后**
同一轮两者共存时优先报红线：安全结论比工具链结论更该先被人看到。
测试 `redlineTakesPrecedenceOverInfraInSameRound` 故意把 infra gate 排在链首，
证明优先级靠判定而非链序。

**决策 4：为什么 INFRA_FAILED 不写 `pattern_case` 的 REJECTED**
`pattern_case` 统计的是"这类补丁被门禁拒了"的成熟度信号，V2.3 AUTO 档门槛
（每模式 ≥5 个 pattern_case 且回滚率 <20%）直接用它。环境故障时补丁**从未被判定过**，
记进去等于让工具链的锅永久拉低该 pattern 的可信度。
对照组测试 `reviewFailureStillRecordsRejectedCase` 钉住"正常失败仍要记"，防止这条断言平凡通过。

**决策 5：模块定位不出唯一模块时判据失效，绝不"随便挑一个"**
挑错模块编译会得到"编译通过"的**假绿**，那比失败危险得多——失败会转人工，假绿会一路走到提 MR。
三种定位失败场景（补丁跨模块 / 文件在根级 / 模块目录无 pom）各自给出不同的 issue 文本，
因为这段文本是人工唯一能看到的行动指引，只写"环境故障"三个字等于没写。

**决策 6：用退出码而不是报错文本判定"mvn 没跑成"**
`ProcessRunner` 的负数退出码是自己定义的常量，稳定；报错文本随 mvn 版本与语言环境变。
"no POM" 这类 maven 正常退出但判据无效的情况，已在 `resolveMavenTarget` 里提前拦住，
不依赖文本匹配兜底。

**决策 7：单模块仓库优先用根 pom（cloud 系零回归）**
`resolveMavenTarget` 第一条规则就是"根有 pom 则用根"，不看补丁内容。
cloud 系占台账绝大多数样本，不能为了修多模块而弄坏它。

### 3.5 上线步骤

1. 本地全量单测通过（144 → **170**，+26）
2. 重启服务，确认 profile=local、游标续跑正常
3. 回放 AF-20261106-425 观察 outcome 是否不再出现 "no POM"
4. 观察后续实跑轮 summary 里的 `patch.infraFailed`，长期为 0 才算修复生效

### 3.6 回滚方案

改动全部在 autofix-service 内，无 DDL、无配置变更、无外部接口变更。
回滚 = revert 本次提交并重启服务。
`GateResult` 是 record 加组件，全库无任何 `new GateResult(...)` 直接构造（已核验），
故不存在外部调用方的兼容性风险。

## 四、验证

### 4.1 单元测试：144 → 170 全绿

| 新增测试文件/用例组 | 例数 | 钉住什么 |
|---|---|---|
| `CompileGateModuleResolutionTest`（新建） | 13 | 单模块用根 pom / 多模块取补丁首段 / 同模块多文件不误判跨模块 / 跨模块失效并列明模块名 / 模块无 pom / `pom.xml` 是目录不算文件 / 根级文件 / 解析不出文件 / diff 尾部时间戳不干扰 / infra 三态互斥 / 只有 `infra()` 能造出判据失效 |
| `ReviewPipelineTest`（追加） | 6 | infra 立即终止且 `verifyNoInteractions(llmClient)` / 不消耗轮数预算 / 红线优先于 infra / 终止理由取 infra finding 而非别的 gate 失败 / `⚙` 符号 / 符号优先级 |
| `PatchFlowOutcomeMappingTest`（新建） | 7 | 审查 REDLINE 映射为 `REDLINE`（死三元修复）/ 三种状态各有各的 outcome / infra 不记 REJECTED + 两个对照组 / 未过一律不碰远端且清理 worktree |

### 4.2 真实 worktree 端到端对照（确定性验证）

回放是 LLM 驱动的、结果不确定，不能拿它当修复证明。故手工建了与流水线同基线的 worktree 直接对照：

```
git worktree add --detach .autofix-wt/verify-chat origin/master   # 182e3797，与流水线一致
```

| 命令 | 结果 |
|---|---|
| 修复前 `mvn -q compile`（cwd=worktree 根） | **失败**：`there is no POM in this directory (/Users/weizy/IdeaProjects/.autofix-wt/verify-chat)` —— 与 14:22 回放里的报错一字不差 |
| 修复后 `mvn -q -f <wt>/chat-service/pom.xml compile` | **exit 0，7 秒** |

产物核验（防止"exit 0 但空跑"）：`chat-service/target/classes` 下 **767 个 .class**，
且 AF-425 要改的两个类都真实编译出来了：

```
.../target/classes/com/xiaoluyy/chatService/push/oppo/SendNotificationOPPO.class
.../target/classes/com/xiaoluyy/chatService/push/pusher/impl/AndroidPusherImpl.class
```

子模块能独立编译的原因：`chat-service/pom.xml` 依赖的是私服上的 **RELEASE** 版兄弟构件
（`chat-thrift:1.5.17-RELEASE`、`chat-dubbo-api:1.0.0-RELEASE`），不是兄弟 SNAPSHOT，
因此不需要先在本地构建兄弟模块。验证用 worktree 已 `git worktree remove` 清理。

### 4.3 回放复测：编译门修好了，但暴露出上游的另外两个缺陷

修复后连跑 3 次 AF-20261106-425 回放（含修复前那次共 4 次）：

| # | 时间 | outcome | 直接原因 | 归属 |
|---|---|---|---|---|
| 1 | 14:22 | REVIEW_FAILED | compile `no POM` | **B3 本次已修** |
| 2 | 16:02 | ABORTED | 补丁路径缺 `chat-service/` 模块前缀 | B2（LLM 输出，偶发） |
| 3 | 16:09 | ABORTED | `corrupt patch at line 22` | LLM diff 格式损坏 |
| 4 | 16:13 | ABORTED | 上下文不匹配 | B2（LLM 输出，见下） |

第 4 次走得最远：路径正确、修复逻辑也正确（token 空校验 + 单独 catch `IllegalArgumentException`），
但 `git apply` 在第二个 hunk 失败。字节级比对定位到根因——**LLM 把最后两行上下文的缩进各少写了 1 个空格**：

```
补丁第24行 / 文件第60行
  补丁声称: '       }'   (前导空格 7)
  文件实际: '        }'   (前导空格 8)
补丁第25行 / 文件第61行
  补丁声称: '   }'   (前导空格 3)
  文件实际: '    }'   (前导空格 4)
```

补丁其余部分逐字节正确。同时核验了**代码切片本身零误差**（25 行与真实文件完全一致），
即上下文提供者没有问题，偏差纯粹产生于 LLM 生成阶段。

### 4.4 38 份历史回放快照的判定分布（用于判断后续投入方向）

| 份数 | 判定 |
|---|---|
| 10 | LLM 未产出 patch 字段 |
| 7 | 敏感包命中 `patient` 硬编码红线 |
| 7 | （无判定行） |
| 4 | LLM 拒绝/无法修订（**含 14:22 那次被误归因的 no POM**） |
| 4 | 上下文不匹配（缩进/内容漂移） |
| 2 | 模式风险等级 REDLINE |
| 1 | patch 不含 unified diff 标记 |
| 1 | 全 gate 绿但置信度 medium |
| 1 | 路径不存在（缺模块前缀） |
| 1 | LLM diff 格式损坏 |

「上下文不匹配」占 4/38 ≈ 10%，是 `git apply --ignore-whitespace` 的潜在收益面（见遗留待办 2）。
最大单档是「LLM 未产出 patch 字段」10 份，属另一类问题。

### 4.5 回放未污染生产数据（边界契约复验）

4 次回放后核验台账：`AF-20261106-425` 的 `branch_name` / `mr_url` 仍为空、`confidence` 仍为 `high`，
`pattern_case` 中该工单记录数为 **0**。回放的"不推卡片/不进 pattern_case/不写台账 patch 列"契约成立。
期间 15:59 的实跑轮正常完成（`failed=0`，游标 15:22:57 → 15:59:54 续跑）。

## 五、问题记录

**问题 1：SearchReplace 的模糊匹配把我 original_text 里的错字写进了文件，破坏了原本正确的注释**
- 现象：`UnitTestGate` 类注释原有「由 ReviewPipeline **跨**轮比对」，被我 original_text 里的错字「**跳**轮」覆盖
- 根因：编辑工具对 original_text 做了模糊匹配，我的错字没有导致匹配失败，而是被当成正确内容写入
- 解决：立即改回；并用 `git diff` 审所有被删除的行（破坏只可能出现在 `-` 行），确认无其它污染
- 以后怎么避免：**每次批量编辑后必须 `git diff` 复核 `-` 行**，确认每一处删除都是有意的；
  不能只看 `+` 行

**问题 2：新增注释里连打 4 个错字**
- 现象：「暂露」（应为暴露）、「定不出」（定位不出）、「跳模块」（跨模块）、「继不」（绝不）、「迟旱」（迟早）
- 根因：长段中文注释一次性写入时未回读校验
- 解决：全部修正，并用 python 扫描确认 0 处 CJK 异常空格
- 以后怎么避免：注释是给人看的排障依据，错字会误导；写完必须回读 diff 逐字核对

**问题 3：服务健康探针端口用错，得出过错误的"已停净"结论**
- 现象：一直探 `8899`，实际服务监听 `18090`（`application.yml` 第 2 行），`/actuator/health` 未启用
- 根因：沿用了未经核实的端口假设
- 解决：改为 `lsof -iTCP:18090` + `ps` + http 三重确认；判停以"无进程 + 无监听"为准，不以 health 码为准
- 以后怎么避免：探活前先 `grep port` 确认真实端口

**问题 4：sqlite 列名靠猜，连续两次报错**
- 现象：先后用了 `occur_count`、`patch_outcome`、`patch_status`，实际列名是 `hit_count`、`branch_name`、`mr_url`
- 根因：未先查 schema
- 解决：`.schema fix_record` 拿到真实列名后重查
- 以后怎么避免：查 sqlite 前先 `.schema`；**且绝不用 `2>/dev/null` 吞掉报错**（上次正是它把列名错误伪装成"查询结果为空"，导致我误判 dry-run 违反契约写了台账）

## 六、遗留待办

1. **B1：chat_service 用 HTTPS remote，`git fetch origin` 在非交互 shell 下必然失败**
   已核实 `git remote -v` 为 `https://codeup.aliyun.com/.../chat_service.git`，
   而 cloudmanageapi / cloudonlineapi / order_service 用的是 SSH（`git@codeup.aliyun.com:...`）。
   后果：只能用陈旧的本地 `origin/master@182e3797`（**2026-07-28**，距今三个月），
   报告显示「⚠ 堆栈行号未对上」，诊断置信度受损。
   修法极便宜（改 remote 为 SSH），但属于用户工作仓库的 git config，**未擅自改动**。
   这也是将来切 `patch.mode=full` 的硬阻塞（push 同样会失败）。

2. **B2：LLM 补丁输出的三类格式偏差**（缺模块前缀 / diff 损坏 / 上下文缩进少 1 空格）
   两个候选方向，都需决策后再动：
   - `git apply --ignore-whitespace`：只放宽**上下文匹配**，新增行仍逐字插入，
     可救「缩进少 1 空格」这类（历史占比约 10%）；属于放宽 apply 门禁的安全语义，需明确授权
   - prompt 侧：`DiagnosisPromptBuilder` 第 72 行的格式示例是**不带模块前缀**的
     `--- a/src/main/java/com/x/order/OrderServiceImpl.java`，而规则 7 要求"用切片标题里的仓库内相对路径"。
     示例形状与规则冲突，疑似诱导模型丢掉模块前缀。可加一条多模块示例并把规则写死

3. **`reviewFailed` 计数仍把 REDLINE 合并统计**（`AutoFixPipeline` 的 patch 汇总）
   `PatchFlow` 侧的 outcome 已区分，但日报口径仍合并。本次只新增了 `infraFailed`，
   未拆分 REDLINE，避免一次改动动太多展示口径。

4. **`unit-test` gate 长期空过**
   `findTestClasses` 找不到对应测试类即 `passWithNote` 返回，`mvn test` 根本不被调用。
   AF-425 就是这种情况（报告显示 `unit-test✓` 实为空过）。
   这是设计上的降级（"没写测试"是存量事实，不该由本补丁背锅），但报告用 `✓` 呈现容易被误读为"测试跑过了"，
   建议改为独立符号或在报告里显式写"未执行"。

5. **切 `patch.mode=full` 的前置条件未满足**
   B1（HTTPS remote）会让 push 直接失败；`allowPush:false` 的风险也未排除。
   2026-11-05 已明确暂不切，本次不改变该决定。

## 七、附：产物位置

| 产物 | 路径 |
|---|---|
| 回放 JSON（修复后 3 次） | `target/replay-AF-425-after-fix.json`、`target/replay-AF-425-run1.json`、`target/replay-AF-425-run2.json` |
| 回放快照报告（修复后 3 次） | `~/.autofix/reports/replay/AF-20261106-425-20261106-160209.md`（缺模块前缀）、`-160922.md`（diff 损坏）、`-161342.md`（上下文缩进偏差） |
| 误归因化石（修复前） | `~/.autofix/reports/replay/AF-20261106-425-20261106-142230.md` |
| 服务日志 | `logs/autofix-20261106-155936-compile-gate-fix.log` |
