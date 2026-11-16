package com.weizy.autofix.report;

import com.weizy.autofix.context.CodeContext;
import com.weizy.autofix.config.AutoFixProperties;
import com.weizy.autofix.llm.LlmDiagnosis;
import com.weizy.autofix.signal.FingerprintAggregator;
import com.weizy.autofix.signal.SlsErrorPuller;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 完整证据报告落盘: ~/.autofix/reports/AF-xxx.md (卡片超长截断的兜底)。
 */
@Slf4j
@Component
public class ReportWriter {

    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("yyyyMMdd");
    private static final DateTimeFormatter DRY_TS = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");

    private final AutoFixProperties props;
    /** 编号自增种子: 用 currentTimeMillis()%1000 作起点, 同毫秒多条不撞号 */
    private final AtomicInteger seq = new AtomicInteger((int) (System.currentTimeMillis() % 1000));

    public ReportWriter(AutoFixProperties props) {
        this.props = props;
    }

    public Path write(String afNo, FingerprintAggregator.AggregatedError agg,
                      CodeContext ctx, Optional<LlmDiagnosis> diagnosis, String cardText) {
        return write(afNo, agg, ctx, diagnosis, cardText, false);
    }

    /**
     * @param dryRun true 时落 reports/dryrun/, 与真实工单目录隔离(试跑产物不参与工单检索)
     */
    public Path write(String afNo, FingerprintAggregator.AggregatedError agg,
                      CodeContext ctx, Optional<LlmDiagnosis> diagnosis, String cardText, boolean dryRun) {
        Path dir = reportDir(dryRun);
        try {
            Files.createDirectories(dir);
            Path file = dir.resolve(afNo + ".md");
            String content = buildReport(afNo, agg, ctx, diagnosis, cardText);
            Files.writeString(file, content, StandardCharsets.UTF_8);
            log.info("报告已落盘: {}", file);
            // 双写只在真实工单发生: 试跑报告落进被治理仓库会污染别人的 git status
            if (!dryRun && props.getReport().isRepoCopyEnabled()
                    && ctx.getRepoPath() != null && !ctx.getRepoPath().isBlank()) {
                writeRepoCopy(afNo, Path.of(ctx.getRepoPath()), content);
            }
            return file;
        } catch (Exception ex) {
            // 写报告失败不能拖垮整条流水线(卡片已推送/台账还需记录), 只记错不抛
            log.error("报告写入失败 {}: {}", afNo, ex.getMessage(), ex);
            return dir.resolve(afNo + ".md");
        }
    }

    /**
     * 双写一份到被治理工程 {repo}/.autofix/AF-xxx_修复报告.md: 一线开发在
     * 自己仓库里就能 grep 到历史诊断与四要素, 不用知道 ~/.autofix 在哪。
     * 失败只 WARN 不阻断(仓库目录只读权限/被删除都不该影响主报告)。
     */
    public void writeRepoCopy(String afNo, Path repoRoot, String content) {
        try {
            Path dir = repoRoot.resolve(".autofix");
            Files.createDirectories(dir);
            Path file = dir.resolve(afNo + "_修复报告.md");
            Files.writeString(file, content, StandardCharsets.UTF_8);
            log.info("报告已双写至工程内: {}", file);
        } catch (Exception ex) {
            log.warn("工程内报告双写失败 {} (不阻断): {}", afNo, ex.getMessage());
        }
    }

    /**
     * V2.2 补丁链路事后追加小节(主报告)。
     *
     * 补丁链路在卡片推送与报告落盘**之后**才跑完(推送不可逆, 必须先发生),
     * 它的产出(分级原因/审查证据链/MR 链接)只能追加——重建整份报告会把
     * 已推送卡片引用的内容换掉, 卡片与报告就对不上了。
     * 工程内副本不追加: 它是诊断时点的快照, 补丁进展以主报告为准(同一工单
     * 两份文档各自职责不同, 不追求逐字同步)。
     */
    public void appendSection(String afNo, boolean dryRun, String markdown) {
        if (markdown == null || markdown.isBlank()) {
            return;
        }
        try {
            Path file = reportDir(dryRun).resolve(afNo + ".md");
            if (Files.exists(file)) {
                Files.writeString(file, markdown, StandardCharsets.UTF_8,
                        java.nio.file.StandardOpenOption.APPEND);
            } else {
                log.warn("报告不存在, 无法追加补丁小节: {}", file);
            }
        } catch (Exception ex) {
            // 追加失败不阻断补丁链路主流程(分支/MR 已产出), 只损失报告可回放性
            log.error("报告追加失败 {}: {}", afNo, ex.getMessage());
        }
    }

    /** 报告目录; 流水线需要它来算卡片里引用的绝对路径, 必须与 write() 落盘位置一致 */
    public Path reportDir(boolean dryRun) {
        Path dir = Path.of(props.getWorkdir(), "reports");
        return dryRun ? dir.resolve("dryrun") : dir;
    }

    /**
     * 下一个工单号 AF-yyyyMMdd-NNN。
     * 不能用 currentTimeMillis()%1000 直取: 同毫秒/相隔整秒的两条会撞号,
     * 而 af_no 是台账主键, 撞号 = 静默丢一条修复记录。
     */
    public String nextAfNo() {
        return "AF-" + LocalDate.now().format(DATE) + "-"
                + String.format("%03d", Math.floorMod(seq.getAndIncrement(), 1000));
    }

    /** 试跑编号: 带时分秒(同一天多次试跑不互相覆盖), 且不占 AF- 工单号空间 */
    public String nextDryRunNo() {
        return "DRY-" + LocalDateTime.now().format(DRY_TS) + "-"
                + String.format("%03d", Math.floorMod(seq.getAndIncrement(), 1000));
    }

    String buildReport(String afNo, FingerprintAggregator.AggregatedError agg,
                       CodeContext ctx, Optional<LlmDiagnosis> diagnosis, String cardText) {
        var e = agg.getLast();
        StringBuilder sb = new StringBuilder();
        sb.append("# ").append(afNo).append(" 诊断报告\n\n");
        sb.append("## 错误证据\n\n```\n").append(e.getRaw()).append("\n```\n\n");
        sb.append("## 聚合信息\n\n");
        sb.append("- 指纹: `").append(agg.getFingerprint()).append("`\n");
        sb.append("- 次数: ").append(agg.getCount()).append(" (首末时间: ")
                .append(SlsErrorPuller.format(agg.getFirstSeen())).append(" ~ ")
                .append(SlsErrorPuller.format(agg.getLastSeen())).append(")\n");
        sb.append("- 环境: ").append(agg.envLabel()).append("\n\n");

        CodeContext.RequestContext rc = ctx.getRequestContext();
        if (rc != null) {
            // 报告必须留下这一块: 人要能核对 LLM 到底看到了什么证据。
            // 诊断结论与入参矛盾时(入参明明是空串、结论却说某字段缺失),
            // 只有报告里摆着入参才能当场发现——AF-20261109-335 就是这么误判并一路过完四道 gate 的。
            sb.append("## 同请求上下文(按 logId 反查生产日志)\n\n");
            sb.append("- logId: `").append(rc.getLogId()).append("`\n");
            if (rc.getRequestUri() != null || rc.getRequestMethod() != null) {
                sb.append("- 请求: ");
                if (rc.getRequestMethod() != null) {
                    sb.append(rc.getRequestMethod()).append(' ');
                }
                sb.append(rc.getRequestUri() == null ? "(未提取到 URI)" : rc.getRequestUri()).append('\n');
            }
            // 与 prompt 同口径: "没提取到"与"提取到空值"分开说, 后者往往就是根因
            if (rc.getRequestParam() != null) {
                sb.append("- **实际入参**: `").append(rc.getRequestParam()).append("`\n");
            } else {
                sb.append("- 实际入参: (该请求日志中未提取到, 不代表入参为空)\n");
            }
            List<String> tl = nullSafe(rc.getTimeline());
            if (!tl.isEmpty()) {
                sb.append("- 执行时间线: 共 ").append(rc.getTotalLines()).append(" 行, 下列 ")
                        .append(tl.size()).append(" 行");
                if (rc.isTruncated()) {
                    sb.append("(节选)");
                }
                sb.append(" · 反查耗时 ").append(rc.getElapsedMs()).append("ms\n");
                sb.append("\n```\n");
                for (String l : tl) {
                    sb.append(l).append('\n');
                }
                sb.append("```\n");
            }
            sb.append('\n');
        }

        sb.append("## 代码上下文\n\n");
        if (ctx.getRepoName() != null) {
            sb.append("- 仓库: ").append(ctx.getRepoName()).append('\n');
            sb.append("- 代码版本: ").append(ctx.getGitVersion())
                    .append(ctx.isLineVerified()
                            ? " (堆栈行号已对上, 与线上运行版本一致)\n"
                            : " (⚠ 堆栈行号未对上, 代码版本可能与线上不一致, 按方法名定位)\n");
        }
        if (ctx.getSqlText() != null) {
            sb.append("\n### 出错 SQL\n\n```sql\n").append(ctx.getSqlText()).append("\n```\n");
        }
        List<CodeContext.TableMeta> metas = nullSafe(ctx.getTableMetas());
        if (!metas.isEmpty()) {
            sb.append("\n### 表元数据(dgate 实查)\n\n");
            for (CodeContext.TableMeta t : metas) {
                sb.append("- ");
                if (t.getDatabase() != null && !t.getDatabase().isBlank()) {
                    sb.append(t.getDatabase()).append('.');
                }
                sb.append(t.getTableName());
                if (t.getDescription() != null && !t.getDescription().isBlank()) {
                    sb.append("(").append(t.getDescription()).append(")");
                }
                sb.append(": ").append(t.getNumRows()).append("行, 数据").append(t.getDataMb()).append("MB, 索引 ")
                        .append(nullSafe(t.getIndexes()).size()).append("个\n");
                for (String idx : nullSafe(t.getIndexes())) {
                    sb.append("  - ").append(idx).append('\n');
                }
            }
        }
        for (CodeContext.CodeSlice s : nullSafe(ctx.getSlices())) {
            sb.append("\n### ").append(s.getClassName()).append('#').append(s.getMethodName())
                    .append(" (").append(s.getFile()).append(":").append(s.getStartLine()).append(")\n\n");
            sb.append("```java\n").append(s.getCode()).append("```\n");
        }

        sb.append("\n## LLM 诊断\n\n");
        if (diagnosis.isPresent()) {
            LlmDiagnosis d = diagnosis.get();
            sb.append("- 置信度: ").append(d.confidenceLabel())
                    .append(" (补丁资格: ").append(d.patchReady() ? "具备" : "不具备(低置信度只出诊断)")
                    .append(")\n");
            sb.append("- 根因: ").append(orDash(d.getRootCause())).append('\n');
            sb.append("- 影响范围: ").append(orDash(d.getImpactScope())).append('\n');
            sb.append("- 修复定义: ").append(orDash(d.getFixDefinition())).append('\n');
            sb.append("- 防扩散: ").append(orDash(d.getAntiRegression())).append("\n\n");
            sb.append("### 建议方案\n\n");
            int i = 1;
            for (LlmDiagnosis.Suggestion s : d.getSuggestions()) {
                sb.append(i++).append(". [").append(s.typeLabel()).append("] ").append(s.getDescription()).append("\n\n");
                if (s.getPatch() != null && !s.getPatch().isBlank()) {
                    sb.append("```\n").append(s.getPatch()).append("\n```\n\n");
                }
            }
            if (d.getPatch() != null && !d.getPatch().isBlank()) {
                sb.append("\n### 首选补丁建议(未验证, 不落盘; V2.2 起 PatchGenerator 消费)\n\n")
                        .append("```\n").append(d.getPatch()).append("\n```\n");
            }
        } else {
            sb.append("(LLM 未产出诊断)\n");
        }

        sb.append("\n## 推送卡片原文\n\n```\n").append(cardText).append("\n```\n");
        return sb.toString();
    }

    /** 上游 builder 未显式 set 时集合可能为 null, 统一兜底 */
    private static <T> List<T> nullSafe(List<T> list) {
        return list == null ? List.of() : list;
    }

    /** 四要素字段缺失时的占位(验收要求全字段可见, 缺失也要显式呈现而不是悄悄少一行) */
    private static String orDash(String s) {
        return s == null || s.isBlank() ? "(未产出)" : s;
    }
}
