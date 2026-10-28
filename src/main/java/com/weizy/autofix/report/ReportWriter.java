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
            Files.writeString(file, buildReport(afNo, agg, ctx, diagnosis, cardText), StandardCharsets.UTF_8);
            log.info("报告已落盘: {}", file);
            return file;
        } catch (Exception ex) {
            // 写报告失败不能拖垮整条流水线(卡片已推送/台账还需记录), 只记错不抛
            log.error("报告写入失败 {}: {}", afNo, ex.getMessage(), ex);
            return dir.resolve(afNo + ".md");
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
            sb.append("- 置信度: ").append(d.confidenceLabel()).append('\n');
            sb.append("- 根因: ").append(d.getRootCause()).append("\n\n");
            sb.append("### 建议方案\n\n");
            int i = 1;
            for (LlmDiagnosis.Suggestion s : d.getSuggestions()) {
                sb.append(i++).append(". [").append(s.typeLabel()).append("] ").append(s.getDescription()).append("\n\n");
                if (s.getPatch() != null && !s.getPatch().isBlank()) {
                    sb.append("```\n").append(s.getPatch()).append("\n```\n\n");
                }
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
}
