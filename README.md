# autofix-service

从生产 SLS 的 ERROR 日志出发，自动完成「聚合去噪 → 定位代码 → LLM 根因诊断 → 生成补丁 → 四门审查 → 建分支提 MR」，**人只负责点合并**。

当前形态：**V2.2 半自动闭环**。系统产出 MR，合并动作必须由人执行（V2.3 的免审自动合入未做，但分级机制已为它预留台账口径）。

> 📐 **完整架构见 [docs/【架构】autofix-service 整体架构设计.md](docs/【架构】autofix-service%20整体架构设计.md)**
> 本 README 只负责快速上手；分层结构、三个状态机、补丁链路六段、审查四门、存储模型、
> 11 条关键设计取舍与已知局限都在架构文档里。

---

## 能力边界

| 维度 | 实际能力 |
|---|---|
| 读 | SLS 生产日志、7 个被治理仓库的 git 对象、dgate 表元数据、linglu MCP |
| 写 | **会写**：隔离 worktree、`fix/AF-*` 与 `merge/AF-*` 分支、推送远端、创建 MR、钉钉卡片、本地 SQLite 台账 |
| 不写 | 被治理仓库的**开发者工作副本**（全程只读，靠 worktree 物理隔离）、生产数据库、生产代码 |
| 人工闸门 | MR 合并；`patch.mode=off/dry-run` 时连分支都不建 |

> ⚠️ **本文件早期版本写着「本服务全程只读，不碰 git 写操作、不开 MR、不改代码」——那是 V1 的边界，V2.2 起已不成立，现已纠正。**
> 这类「按设计意图而非实际行为下笔」的陈述在本工程已出过两次（另一次是 `AdminController` 类注释声称「服务只监听 localhost」，实测监听 `*:18090`，由 `642f43e` 修正）。
> 规矩：**描述运行时行为的文字必须能被一条命令证伪**，写的时候顺手验一次。

试点范围：`patch.include-services` 限定 cloudonlineapi / cloudmanageapi / cloudframeworkapi / cloudreportapi 四个云系服务；`sls.logstores` 接了 7 个（另含 order-service / passport-service / data-service）。

### 交互方式

当前以钉钉 Stream 为第一个通道实现，支持在群里 @机器人 对问题卡片进行对话式处置（豁免、直接修、复查、已上线、待上线等）。

命令处理层与通道解耦——`ReplyIntentParser`（意图解析）和 `ReplyCommandService`（命令路由）是通道无关的，新通道只需实现一个消息接收适配器即可复用全部命令逻辑。后续可按需接入飞书、企业微信或自定义协议通道。

---

## 启动

```bash
# 方式一: 脚本(日志落 logs/autofix-<日期>.log, 端口 18090)
bash start.sh          # 内部已指定 JDK 21 的 JAVA_HOME
bash stop.sh

# 方式二: 直接跑
JAVA_HOME=<jdk21 路径> mvn spring-boot:run
```

**JDK 必须 21**：`pom.xml` 声明的编译目标是 17，但实测运行/编译都用 JDK 21。用 brew 默认 JDK 会让 **Lombok 静默失效、满屏「找不到符号」**——报错看起来像代码问题，实际是工具链问题。

### 配置

凭证走 `src/main/resources/application-local.yml`（**已 gitignore，严禁入库**），或用环境变量：

```
AUTOFIX_LLM_KEY / AUTOFIX_DINGTALK_WEBHOOK / AUTOFIX_DINGTALK_SECRET /
AUTOFIX_SLS_AK_ID / AUTOFIX_SLS_AK_SECRET
```

`application.yml` 里所有敏感键都是 `${}` 占位符，不含真实值。

> ⚠️ **配置优先级坑**：`spring.profiles.active=local`，local 文件优先级更高。同一个键两处都有值时，改 `application.yml` **静默无效**（实测改 `llm.model` 后重启照样撞 403）。
> 排查手段：`GET /admin/mcp/status` 会回显生效值——让生效值可见是发现覆盖问题最便宜的办法。

> ⚠️ **不要把令牌粘进任何 AI 对话**。2026-11-16 曾因此轮换过一次 SLS AK/SK。改 gitignored 的密钥文件前先用 grep 只取键名与行号定位，**不整文件读取**——读也是泄露面。

---

## 常用接口

服务只监听 `127.0.0.1`（`642f43e` 刻意收紧），`/admin/**` **全部无鉴权**。完整端点清单见架构文档附录。

| 接口 | 说明 | 副作用 |
|---|---|---|
| `GET /health` | 健康 + 各配置就绪位 + logstores + repoMapped | 无 |
| `POST /run/now` | 手动触发一轮（不等定时） | 写台账、可能推卡片 |
| `GET /admin/stats` | 双口径统计（含 `resolvedTickets`） | 无 |
| `GET /admin/exemptions` | 豁免规则与命中（含 `unexpectedHits`） | 无 |
| `GET /admin/digest/preview` | 日报预览（只生成不推送） | 无 |
| `GET /admin/mcp/status` | MCP 接入状态（**绝不回显令牌值**） | 无 |
| `POST /admin/{afNo}/patch-replay?confirm={afNo}` | 回放补丁链路（dry-run） | **不碰远端、不写台账** |
| `POST /admin/recheck?afNos=AF-xxx,AF-yyy&window=7d` | 豁免工单定向复查：重扫最近日志 + 当前代码 | **只读台账、不改状态、不停用豁免规则、不推卡片** |
| `POST /admin/{afNo}/patch-deliver?confirm={afNo}` | 人工触发真实交付 | **推分支 + 建 MR + 写台账 + 推交付卡** |
| `POST /admin/{afNo}/merged?by=<名字>` | 标记 MR 已人工合入 | 工单转 RESOLVED |
| `POST /admin/{afNo}/status?to=<状态>` | 改工单状态（严格解析，未知值不回落 OPEN） | 写台账 |

`confirm` 参数必须原样回传工单号：误触 `patch-deliver` 的代价是一个真实分支 + 一个真实 MR，所以要求把工单号再打一遍，而不是一个 `?force=true` 就能过。

---

## 产物位置

| 产物 | 路径 |
|---|---|
| 诊断报告 | `~/.autofix/reports/AF-*.md` |
| 报告备份 / 回放快照 / 交付快照 / 试跑报告 | `~/.autofix/reports/{backup,replay,deliver,dryrun}/` |
| 报告双写（开发者在自己工程里就能看到） | `<被治理工程>/.autofix/AF-*_修复报告.md` |
| 台账（SQLite 三张表） | `~/.autofix/ledger.db` |
| 拉取游标 | `~/.autofix/state.json` |
| 应用日志 | `~/.autofix/logs/` 与 `<项目根>/logs/`（两套，见下） |
| 隔离 worktree | `<被治理仓库同级>/.autofix-wt/{service}-{afNo}-{runId}` |
| 模式库（进版本库） | `patterns/*.md` |
| 诊断/交付卡片、日报 | 钉钉群 |

**两套日志别只看一套**：`~/.autofix/logs/` 是 logback 文件日志；`<项目根>/logs/autofix-<日期>.log` 是 `start.sh` 重定向的 stdout。**排查启动失败必须看后者**——前者要等 logback 初始化完才有内容，启动早期的失败根本进不去。

---

## 测试

```bash
JAVA_HOME=<jdk21 路径> mvn test      # 328 例
```

涉及 SQL 语义的测试（schema 迁移、聚合口径、`MAX(rowid)` 遮蔽）一律用**真实 SQLite 临时库**，不用 mock——那些语义内存假实现验不了。涉及日志输出的用 `ListAppender` 断言级别与文本。

---

## 配置速查

21 个配置段（另有标量键 `workdir`），全量占位在 `application.yml`，逐段都有注释说明「为什么是这个值」。

| 段 | 作用 |
|---|---|
| `sls` | endpoint/AK/project/**logstores**/query。新服务接入 = logstores 加一项 + repos 加映射 |
| `repos` | logstore → 本地仓库路径映射。**key 必须与 logstore 名逐字一致**（按 logstore 名反查），写反了不报错，只会「未找到仓库映射, 跳过代码上下文」 |
| `env.ip-filters` | 按**日志 logId 里携带的被监控应用机器 IP** 过滤，与 autofix 自身部署位置**无关** |
| `filter` | 聚合前抑制的保护性异常（根本不算错误，不计数） |
| `exempt` | 豁免规则（yml 声明 + SQLite 运行时双轨）、`alert-ratio-percent`、`expected` 标记 |
| `transiency` | 发版瞬时错误的观察窗与 span 上限 |
| `status` | `silence-hours`(72) / `auto-resolve-days`(7) 自动推进阈值 |
| `pipeline` | `max-diagnose-per-run`(10) —— 诊断与推送的唯一数量护栏 |
| `patch` | `mode`(off/dry-run/full)、`include-services`、`max-per-run`、`format-fix-attempts`、`max-review-rounds`、`min-green-rounds`、`apply-ignore-whitespace`、`java-home`、`worktree-root` |
| `grading` | 敏感包清单（红线兜底清单**硬编码在代码里**，配置只能加严不能放开） |
| `mr` | Codeup oapi v1 端点、`organization-id`、`api-token`、`target-branch`(恒 `b_merge`) |
| `llm` / `mcp` / `dingtalk` / `dgate` | 模型、linglu MCP、群机器人、元数据 CLI |
| `digest` / `report` / `dedup` / `git` / `mask` / `schedule` / `workdir` | 日报、报告、退避、git 引用与回退、脱敏、调度周期、运行时目录 |

当前 `patch.mode` 在 local profile 里是 **`full` + `max-per-run: 0`** 的组合，这是刻意的：调度轮不自动出补丁，只有人工触发 `patch-deliver` 才会真建分支提 MR。

---

## 部署到服务器

见 **[docs/【部署】服务器化迁移清单.md](docs/【部署】服务器化迁移清单.md)**：两条路线取舍（保持只监听回环 + SSH 隧道 vs 解绑 + 先补鉴权）、六阶段步骤（每步带验证命令）、功能降级矩阵、回滚方案，以及三处容易误判的地方（`ip-filters` 与部署位置无关、`~/.m2/settings.xml` 私服凭证是硬依赖、Codeup SSH 密钥缺失会让 `lineVerified=false` 从而补丁永远过不了审查）。

> **当前尚未常驻化**：进程生命周期绑在启动它的 shell 会话上，会话回收即收 SIGTERM。实测 2026-11-17 死亡 2 次、累计断档 21h+，导致日报断供与状态机积压。本地 launchd 方案未落地。
