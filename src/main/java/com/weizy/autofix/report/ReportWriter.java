package com.weizy.autofix.report;

import com.weizy.autofix.context.CodeContext;
import com.weizy.autofix.config.AutoFixProperties;
import com.weizy.autofix.llm.LlmDiagnosis;
import com.weizy.autofix.signal.FingerprintAggregator;
import com.weizy.autofix.signal.SlsErrorPuller;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.Optional;

/**
 * 完整证据报告落盘: ~/.autofix/reports/AF-xxx.md (卡片超长截断的兜底)。
 */
@Slf4j
@Component
public class ReportWriter {

    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("yyyyMMdd");

    private final AutoFixProperties props;

    public ReportWriter(AutoFixProperties props) {
        this.props = props;
    }

    public Path write(String afNo, FingerprintAggregator.AggregatedError agg,
                      CodeContext ctx, Optional<LlmDiagnosis> diagnosis, String cardText) {
        Path dir = Path.of(props.getWorkdir(), "reports");
        try {
            Files.createDirectories(dir);
            Path file = dir.resolve(afNo + ".md");
            Files.writeString(file, buildReport(afNo, agg, ctx, diagnosis, cardText), StandardCharsets.UTF_8);
            log.info("报告已落盘: {}", file);
            return file;
        } catch (IOException ex) {
            log.error("报告写入失败: {}", ex.getMessage());
            return dir.resolve(afNo + ".md");
        }
    }

    public String nextAfNo() {
        return "AF-" + LocalDate.now().format(DATE) + "-" + String.format("%03d", System.currentTimeMillis() % 1000);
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
            sb.append("- 仓库: ").append(ctx.getRepoName()).append(" HEAD: ").append(ctx.getGitVersion()).append('\n');
        }
        if (ctx.getSqlText() != null) {
            sb.append("\n### 出错 SQL\n\n```sql\n").append(ctx.getSqlText()).append("\n```\n");
        }
        if (!ctx.getTableMetas().isEmpty()) {
            sb.append("\n### 表元数据(dgate 实查)\n\n");
            for (CodeContext.TableMeta t : ctx.getTableMetas()) {
                sb.append("- ").append(t.getTableName());
                if (t.getDescription() != null && !t.getDescription().isBlank()) {
                    sb.append("(").append(t.getDescription()).append(")");
                }
                sb.append(": ").append(t.getNumRows()).append("行, 数据").append(t.getDataMb()).append("MB, 索引 ")
                        .append(t.getIndexes().size()).append("个\n");
                for (String idx : t.getIndexes()) {
                    sb.append("  - ").append(idx).append('\n');
                }
            }
        }
        for (CodeContext.CodeSlice s : ctx.getSlices()) {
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
}
