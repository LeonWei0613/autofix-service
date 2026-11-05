# 【需求】Auto Fix 自动化修复闭环 V2.0

## 一、需求背景

| 字段 | 值 |
|------|------|
| 需求来源 | 内部技术演进（2026-10-27 构想评审，架构方向已拍板：LLM 能力集中在 autofix-service，工程侧不需要 LLM 能力与独立 apikey） |
| 需求背景 | V1.x 模式止步于「日志报警 → 根因分析 → 修复建议」，一线开发仍需二次分析与手工改码。基于已沉淀的问题模式与解决方案，构建从「发现问题」到「自动修复」的端到端闭环：LLM 产出补丁 diff → 门禁审查 → 自动建 fix/merge 分支提 MR → 分级决定人工合入或免审合入 |
| 涉及服务 | autofix-service（独立工程，Spring Boot 3.2.5 + JDK 21）；被治理工程仅作只读上下文 + Git 分支操作对象（cloudonlineapi / order_service / passport_service / data-service，随 `application.yml` 的 `repos` 配置扩展） |
| 涉及数据库表 | ledger.db（SQLite，`~/.autofix/ledger.db`）：新增 `pattern_case` 一张表（V2.2 建）；模式定义用工程内 `patterns/*.md` 文件（随版本库）；`fix_record` 表加 7 列（详见 3.3） |
| 外部依赖 | SLS（prod-xiaolu-logback project）、dgate 元数据 API、百炼 LLM API、钉钉群机器人 webhook、Git（本地仓库 + Codeup/GitLab 远端）、rd-security-expert（可选，缺位时降级关键词扫描） |
| 负责人 | 魏中元 |
| 开发时间 | V1.6 收口：2026-10-29 ~ 10-30；V2.1：2026-11-02 ~ 11-05；V2.2：2026-11-06 ~ 11-19；V2.3：2026-12 起（前置观察 4 周）；V2.4：按需 |

**不动的前提（V1 拍板，V2 继续有效）**：
- 载体必须是独立工程资产，Qoder 只作开发期编码辅助，不进运行时链路；git author 归本人。
- 红线场景（资金/支付/调价/退款、处方/诊断/病历、DDL/DML 数据修复）只出诊断报告，禁止生成补丁。
- 指纹锚点去行号化（`类#方法`）；豁免规则禁用 `LOCATION` 粒度。

## 二、链路梳理

V2.0 目标全链路（一次 runOnce 的完整生命周期）：

```
SLS ERROR 拉取（多 logstore）
  → 指纹聚合（类#方法 锚点）
  → 豁免过滤（MESSAGE_REGEX 等）
  → 模式库匹配（pattern 表，命中即得修复模板/风险等级/gate 集）
  → LLM 诊断（四要素结构化：根因定位/影响范围/修复定义/防扩散）
  → 报告双写（~/.autofix/reports/AF-{afNo}.md + {工程}/.autofix/AF-{afNo}_修复报告.md）
  → 分级判定（按补丁 diff 性质：半径 × 可验证性 × 敏感包）
       ├─ 红线 ──────────────→ 卡片 + 工单，止步
       ├─ 半自动（P1）→ PatchGenerator → worktree 应用 → ReviewPipeline（≤5 轮 gate 链）
       │                    → GitOps 双基准对齐（fix/AF-* ← master，merge/AF-* ← b_merge cherry-pick）
       │                    → 推 MR 到 b_merge → 人工点合入
       └─ 免审（P2，V2.3 起）→ 同上半自动流程 → gate 全绿 + 预算内 → 自动合入 b_merge
  → 台账回写（mode/branch/mr_url/review_rounds/reverted）
  → 熔断与日报（digest）
```

与现状（V1.6 未提交）的衔接：`runOnce(dryRun)`、豁免规则、状态机自动推进、多工程仓库映射（`repos` 配置 + `CodeContextProvider`）已就绪，本期在其后追加「补丁 → 分支 → MR → 审查」四段。

## 三、技术方案

### 3.0 迭代划分总览

| 迭代 | 主题 | 核心交付物 | 验收标准 | 工期 |
|------|------|-----------|---------|------|
| V1.6（收口） | 存量收口 + 债务清理 | 提交 +1581 行存量（豁免/状态机/dryRun/多仓库映射）；重置已暴露凭证（钉钉 webhook+secret、百炼 key）；ledger.db 结构快照备份 | git log 干净（Conventional Commits）；日报与豁免 dryRun 零误伤复跑通过；`~/.autofix` 无明文新凭证 | 0.5d |
| V2.1 | 模式库 + 四要素报告 | `patterns/` 模式库目录（markdown reference，随版本库）；`PatternLibrary` 文件加载与内存索引；`PatternMatcher`；`DiagnosisPromptBuilder` 升级四要素 JSON 输出；`ReportWriter` 双写工程内 `AF-{afNo}_修复报告.md`；种子模式归集（86 报告 + 49 工单人工提炼 ≥15 条） | 新工单报告含四要素全字段；工程内报告可检索可 grep；模式命中率入日报统计 | 2d |
| V2.2 | 半自动闭环（核心） | `PatchGenerator`/`PatchApplier`/`GitBranchOperator`/`ReviewPipeline`/`MrPublisher`；多轮自查状态机（≤5 轮）；`fix_record` 扩列；敏感包清单配置 | **1 条真实工单端到端**：ERROR → 补丁 → fix/merge 分支 → MR 挂到 b_merge → 人工合入 → 台账闭环；全流程报告可回放 | 8~10d |
| V2.3 | 分级治理 + 免审通道 | `auto-merge` 三态配置；变更预算限流（`BudgetGuard`）；自动回滚（`AutoReverter`）；全局熔断（`CircuitBreaker`）；模式成熟度统计 | 日志类/判空类某模式连续 5 次人工确认零回滚后开免审，试运行 1 周零回滚零逃逸 | 5d + 观察 4 周 |
| V2.4（按需） | 多租户预留 + 接入层 | `LlmClient` 抽 `KeyProvider`/`ModelRouter` 接口（默认单 key 实现，不提前实现按工程路由）；`autofix-spring-boot-starter` 探针模块化评估；Stream 模式群消息驱动（复用 `docs/待启动-群消息回复解析改造方案.md`，触发条件不变） | KeyProvider 接口合入不改变默认行为（回归全绿） | 触发后 2.5d+ |

依赖关系：V2.1 → V2.2 → V2.3 严格串行（模式库是分级判定的输入，半自动是免审的前置）；V2.4 独立，随时可插。

### 3.1 改动点清单

**V2.1 模式库与报告规范**

| 服务 | 文件/类 | 改动类型 | 说明 |
|------|---------|---------|------|
| autofix-service | patterns/*.md（新增目录） | 新增 | 模式库声明态载体：markdown + YAML frontmatter（pattern_key / problem_type / root_cause_tpl / fix_tpl / risk_level / verify_gates / status），随工程进版本库，git 可 diff 可 review，agent 与人可直接读写 |
| autofix-service | ledger/PatternLibrary.java | 新增 | 启动时全量加载 `patterns/` 目录 → 内存 Map（模式量级百级）；`byKey(patternKey)` O(1) 查询；文件解析失败 fail-fast（与台账同纪律） |
| autofix-service | pipeline/PatternMatcher.java | 新增 | 指纹 → 模式匹配：按 `pattern_key`（异常类型 + 首业务帧锚点，与指纹同口径）精确匹配，未命中返回 null 走通用诊断路径 |
| autofix-service | llm/DiagnosisPromptBuilder.java | 修改 | 输出契约扩为四要素 + patch 结构（`root_cause` / `impact_scope` / `fix_definition` / `anti_regression` / `patch` / `confidence`，snake_case `@JsonProperty`） |
| autofix-service | llm/LlmDiagnosis.java | 修改 | 新增四要素字段与内部 record；`confidence < 0.6` 时整体降级为纯诊断（不进补丁流程） |
| autofix-service | report/ReportWriter.java | 修改 | 新增 `writeRepoCopy(afNo, repoRoot, content)`：`{repo}/.autofix/AF-{afNo}_修复报告.md`；目录不存在则建；写失败不阻断主流程（记 WARN） |
| autofix-service | config/AutoFixProperties.java | 修改 | 新增 `pattern.enabled`、`report.repo-copy-enabled` 配置开关 |

**V2.2 半自动闭环**

| 服务 | 文件/类 | 改动类型 | 说明 |
|------|---------|---------|------|
| autofix-service | patch/PatchGenerator.java | 新增 | 由 `LlmDiagnosis.patch` 产出补丁对象；调用 `git apply --check` 预校验；失败即 `ABORTED`（不重试拼装，防 LLM 硬凑） |
| autofix-service | patch/PatchApplier.java | 新增 | 在 `autofix` 专用 worktree 上 `git apply`（`git worktree add {repo}/../.autofix-wt/{service}`；不污染开发目录，与 `git.ref + fallback-to-worktree` 兜底逻辑并存） |
| autofix-service | gitops/GitBranchOperator.java | 新增 | 固化 git-fix-branch-flow 双基准对齐：`git fetch` → 从 `origin/master` 派 `fix/AF-{afNo}` 应用补丁并提交（Conventional Commits + trailer `Fixes: AF-{afNo}`）→ 从 `origin/b_merge` 派 `merge/AF-{afNo}` cherry-pick 消冲突 → push 两分支 |
| autofix-service | gitops/MrPublisher.java | 新增 | 通过 Codeup/GitLab API 创建 MR（目标 `b_merge`，源 `merge/AF-{afNo}`）；无 API 凭证时降级为 push 分支 + 卡片贴仓库链接（`outcome=MR_FALLBACK`） |
| autofix-service | review/ReviewPipeline.java | 新增 | gate 链执行器 + 多轮状态机（详见 3.4 决策 4）：`Gate` 为接口，实现类依次为 `CompileGate`（`mvn -q compile`）、`UnitTestGate`（`mvn test -Dtest=` 增量选择）、`SecurityScanGate`（优先 rd-security-expert CLI，缺位降级敏感关键词扫描）、`DiffChecklistGate`（对照四要素 checklist 的 LLM 自审） |
| autofix-service | review/Gate.java | 新增 | gate 统一契约：`Result run(WorktreeContext ctx)`，`Result` 含 passed/redline/findings |
| autofix-service | review/GateResultAggregator.java | 新增 | 汇总各 gate findings，判定「有新证据/无新证据/红线」，驱动轮次推进 |
| autofix-service | pipeline/AutoFixPipeline.java | 修改 | 接入分级判定（`GradingDecision`）与 ReviewPipeline；`Result.Outcome` 扩 `PATCHED/REVIEW_FAILED/ABORTED/MR_CREATED` |
| autofix-service | pipeline/GradingDecider.java | 新增 | 分级判定：按 diff 半径（文件数/行数/是否含契约文件 `*.thrift`/`*-api` 模块）× 敏感包清单 × 模式风险等级 → `REDLINE / SEMI / AUTO_CANDIDATE` |
| autofix-service | config/AutoFixProperties.java | 修改 | 新增 `grading.*`：`sensitive-packages`（payment/refund/fee/price/auth/prescribe/diagnosis 等）、`max-diff-lines`（默认 80）、`max-diff-files`（默认 3）、`patch.enabled` 总开关 |
| autofix-service | signal/…、admin/AdminController.java | 修改 | 新增 `/admin/{afNo}/review`（人工重跑审查）、`/admin/{afNo}/escalate`（降级人工）只读+本机接口，沿用无鉴权 localhost 形态 |

**V2.3 分级治理**

| 服务 | 文件/类 | 改动类型 | 说明 |
|------|---------|---------|------|
| autofix-service | governance/AutoMergePolicy.java | 新增 | `auto-merge: off / whitelist / on` 三态；whitelist 按 `pattern_key` 灰度 |
| autofix-service | governance/BudgetGuard.java | 新增 | 变更预算：单 MR ≤80 行、单工程单日自动合并 ≤5、全局进行中 ≤2；超预算即降级人工并记原因 |
| autofix-service | governance/AutoReverter.java | 新增 | b_merge 冒烟/契约回归红 → 自动 `git revert`（revert commit 亦带 `Fixes: AF-{afNo}` trailer）+ 钉钉通知；回滚 SLO 30 分钟 |
| autofix-service | governance/CircuitBreaker.java | 新增 | 连续 3 次自动合并引发回滚 → 免审通道全局暂停、`auto-merge` 强制回落 whitelist=∅、告警；人工 `/admin/circuit/reset` 恢复 |
| autofix-service | ledger/CaseStats.java | 新增 | 成熟度聚合查询（扫 `pattern_case`）：某模式案例数 ≥5 且回滚率 0 才可入 whitelist；不与模式文件冗余互写 |
| autofix-service | digest/DigestService.java | 修改 | 日报增加免审合并数/回滚数/熔断状态分节；**免审自动修复不计入治理率与误报率分母**（口径与豁免规则一致） |

### 3.2 接口设计

新增接口均挂既有 `TriggerController`（`/trigger`）与 `AdminController`（`/admin`，仅监听 localhost，无鉴权——多团队开放前先解决鉴权与部署，此为既定限制）：

接口名称：重跑审查
请求方式：POST
请求路径：`/admin/{afNo}/review`
参数说明：`afNo`（工单号，路径参数）；可选 `rounds`（覆盖默认轮数上限，≤5）

接口名称：降级人工
请求方式：POST
请求路径：`/admin/{afNo}/escalate`
参数说明：`afNo`（路径参数）；`note`（降级原因，必填，写入台账）

接口名称：熔断恢复
请求方式：POST
请求路径：`/admin/circuit/reset`
参数说明：`confirm`（固定值 `RESET`，防误触）

内部模块契约（非 HTTP）：`ReviewPipeline.submit(AfTask task) → ReviewOutcome{status, rounds, evidence[], mrUrl}`；`Gate.run(WorktreeContext) → GateResult{passed, redline, findings[]}`。

### 3.3 数据库变更

ledger.db 为 SQLite，建表语句启动时自动执行（幂等），无 DMS/生产库操作：

```sql
-- V2.1: 无表变更。模式定义放工程内 patterns/*.md(声明态, 随版本库);
--        根因/修复模板、风险等级、gate 集都在文件里, PatternLibrary 启动加载。

-- V2.2 案例库(执行态): 每次自动修复记一条案例;
--        成熟度(案例数/回滚率)由聚合查询得出, 不在模式文件里冗余存计数, 避免双写不一致
CREATE TABLE IF NOT EXISTS pattern_case (
    case_id      INTEGER PRIMARY KEY AUTOINCREMENT,
    pattern_key  TEXT NOT NULL,
    af_no        TEXT NOT NULL,
    diff_summary TEXT,                       -- 文件数/行数/是否契约变更
    outcome      TEXT NOT NULL,              -- STABLE / ROLLED_BACK / REJECTED
    occurred_at  INTEGER
);
CREATE INDEX IF NOT EXISTS idx_case_pattern ON pattern_case(pattern_key);

-- V2.2 fix_record 扩列（SQLite ALTER TABLE 增量，重复执行报错则忽略）
ALTER TABLE fix_record ADD COLUMN mode          TEXT;      -- MANUAL / SEMI / AUTO
ALTER TABLE fix_record ADD COLUMN branch_name   TEXT;
ALTER TABLE fix_record ADD COLUMN mr_url        TEXT;
ALTER TABLE fix_record ADD COLUMN review_rounds INTEGER DEFAULT 0;
ALTER TABLE fix_record ADD COLUMN merged_by     TEXT;      -- human / autofix
ALTER TABLE fix_record ADD COLUMN reverted      INTEGER DEFAULT 0;
ALTER TABLE fix_record ADD COLUMN revert_of     TEXT;      -- 被回滚工单的 afNo
```

### 3.4 关键设计决策

**决策 1：LLM 能力中心化（本期拍板）**
LLM 调用、百炼 key、prompt 组装全部收敛在 autofix-service 单体内；被治理工程零 LLM 依赖、零 key。将来若某工程需要独立 apikey/独立模型路由，通过在 `LlmClient` 前加 `KeyProvider` / `ModelRouter` 接口按工程路由实现，核心管线（信号→模式→补丁→审查→GitOps）不感知 key 归属——扩展点在 V2.4 只留接口不留实现，避免提前引入配置复杂度。**V2.0 不做 core/starter 模块拆分**（单体够用，简单优先；starter 探针放 V2.4 评估）。

**决策 2：分级对象是 diff，不是问题类型**
同一根因可对应安全修复（判空）或危险修复（改契约），故 `GradingDecider` 判定输入是补丁 diff 的性质：变更半径（文件数/行数/是否含 `*.thrift` 或 `*-api` 契约模块/是否 DDL）× 敏感包命中（`grading.sensitive-packages`）× 模式库风险等级。敏感包首次命中即强制降级人工——宁可误降不可误放。红线清单（资金/医疗/状态机/契约/DDL/事务并发/鉴权）在 `GradingDecider` 硬编码兜底，不依赖模式库配置，防止误配放开。

**决策 3：审查边界三档**
- 免审自动合并（AUTO_CANDIDATE + 白名单模式 + 预算内）：V2.3 起才可能发生；
- 半自动（SEMI）：自动产出 MR 挂 b_merge，**人工点合入**——V2.2 的默认形态；
- 红线（REDLINE）：只出报告与工单，`PatchGenerator` 不被调用。

**决策 4：多轮自查的终止条件**
自查轮不是「让 LLM 再看一遍」：每轮必须产生**新的可判定证据**（新失败的测试/新扫描发现），否则视为空转。「无新证据连续 2 轮 + 全 gate 绿 + `confidence ≥ 0.8`」才判通过；「同一问题 2 轮未收敛」「任一 gate redline」「轮数达 5」「置信度 < 0.6」「Token 预算超限」任一即硬终止为 `REVIEW_FAILED`；修复后测试由绿变红累计 2 次标记 `UNAUTO_FIXABLE` 并转 `ESCALATED`（写入豁免候选，复用 `ExemptionStore`）。轮数上限 5 是成本护栏，无新证据终止是本质护栏。

> **勘误（2026-11-05）**：上述终止条件里的 **「Token 预算超限」至今未实现**——`ReviewPipeline` 只有
> `maxRounds` 与 `minGreenRounds` 两个旋钮，没有任何 token 判定。原因是当时全链路根本没有 token 计量
> （`LlmClient.chat()` 把响应里的 `usage` 字段整个丢弃），该条件无从实现。计量已于 2026-11-05 落地
> （调用/任务/轮级三层，见 [【优化】LLM token 消耗计量](./【优化】LLM%20token%20消耗计量.md)），这条硬终止
> 第一次具备实现基础；但**阈值定多少需要积累几天真实数据**，故本次只补计量、不顺手加终止条件。
> 另：同段的「无新证据连续 2 轮」在 V2.2 实现为 `minGreenRounds`，默认值已于 T4 从 2 改为 1
> （4 个 gate 里 3 个是确定性判定，第二轮零信息增量），详见 [T4 复测报告](./【Bug修复】审查契约错配修正与T4回放复测.md)。

**决策 5：免审护栏（V2.3 七道闸，按序生效）**
模式成熟度准入（人工确认 ≥5 次且零回滚才可入白名单，按模式灰度而非按等级全局放开）→ 变更预算 → 自动回滚（冒烟红即 revert + 通知，SLO 30 分钟）→ 全局熔断（连续 3 回滚暂停通道）→ 审计追溯（报告/commit trailer/台账三方互链）→ 口径纪律（免审数不计治理率与误报率分母）→ 工程灰度（先 1 个非核心工程试 1 周）。

**决策 6：git-fix-branch-flow 的自动化固化**
人工 skill 的双基准对齐流程（master 派 fix 分支、b_merge 派 merge 分支 cherry-pick 消冲突、推流水线）原样固化为 `GitBranchOperator` 代码；差异点：「谁点合并」从流程默认改为 `auto-merge` 配置项显式决定。skill 仍保留给人工场景（红线工单的人工修复），两者共用同一分支命名规范（`fix/AF-{afNo}`、`merge/AF-{afNo}`）。

**决策 7：修复动作全部发生在 autofix 专用 worktree**
`git worktree add` 到仓库同级 `.autofix-wt/{service}`，与开发者工作区物理隔离；失败/回滚直接 `git worktree remove`，零残留。这是 `fallback-to-worktree` 兜底语义的正向强化。

**决策 8：模式库双轨存储——声明态文件、执行态 SQLite（V2.1 采纳）**
模式**定义**（根因/修复模板、风险等级、gate 集）是知识：放工程内 `patterns/*.md`（YAML frontmatter + markdown 正文），随版本库走——agent 与人可直接读写、git 可 review、脱敏公开时随仓库迁移；运行时由 `PatternLibrary` 启动全量加载（量级百级，内存 Map O(1)），与豁免规则的「yml 声明式 + SQLite 运行时」双轨先例同构。模式**成熟度**（案例数、回滚率）是运行时累积的数据：落 `pattern_case` 表（V2.2）聚合查询，不在文件里冗余存计数——避免文件与库双写不一致。**位置上 patterns/ 放 autofix-service 工程内而非 Qoder skill 目录**：skill reference 只作开发期视图（可做引用型 skill 指向工程路径），工程内文件才是权威源——运行时读取不依赖 Qoder 安装路径，将来部署到服务器或公开 GitHub 时无需搬家。

### 3.5 上线步骤

autofix-service 为本机常驻服务（IDEA 启动 `AutoFixApplication`，`start.sh`/`stop.sh` 备用），无传统多环境发布：

1. V1.6：提交存量改动（`feat: V1.6 exemption/status-machine/dry-run`，Conventional Commits）→ 重置钉钉 webhook/secret 与百炼 key 并更新 `application-local.yml`（该文件 gitignore）→ 重启服务 → 跑一次 `runOnce(dryRun=true)` 复核豁免零误伤
2. V2.1：合码 → 重启 → 观察 3 天日报确认四要素报告与模式命中统计正常 → 手工归集 15 条种子模式
3. V2.2：合码 → **先以 cloudonlineapi 单工程、`patch.enabled=false` 干跑 1 周**（只产出补丁与 gate 结果报告，不建分支不提 MR）→ 打开 `patch.enabled` 选 1 条历史低危工单全链路验证 MR 到 b_merge 人工合入 → 扩到其余 logstore 工程
4. V2.3：确认 V2.2 连续 4 周无 `REVIEW_FAILED` 逃逸 → 配 `auto-merge: whitelist` 放入首个成熟模式 → 观察一周 → 视回滚率决定是否扩白名单
5. 每期迭代完成打 tag（`v1.6.0` / `v2.1.0` / ...），GitHub 脱敏公开仍延后（沿用 2026-10-16 决策与脱敏清单）

### 3.6 回滚方案

1. 代码回滚：每期一个 tag，`git reset --hard v{上一期}` 后重启服务即可，`~/.autofix` 数据不受影响
2. 行为回滚（不动代码）：`patch.enabled` / `pattern.enabled` / `auto-merge` 均为配置开关，置 false 即回到 V1.x 纯报警形态
3. 误合并回滚：`AutoReverter` 自动 `git revert`（V2.3 前（V2.2 阶段）由人工对 `merge/AF-{afNo}` 分支执行 revert，卡片附命令）；台账 `reverted=1` + `revert_of` 链回原工单
4. 数据回滚：`pattern`/`pattern_case` 新表与 `fix_record` 新列均为增量、可空，老代码不读新列——回滚代码无需回滚数据；`ledger.db` 每期迭代前快照一份（`ledger.db.bak-{tag}`）

## 四、问题记录

无
