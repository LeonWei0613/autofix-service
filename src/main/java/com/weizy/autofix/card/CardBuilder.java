package com.weizy.autofix.card;

import com.weizy.autofix.context.CodeContext;
import com.weizy.autofix.llm.LlmDiagnosis;
import com.weizy.autofix.signal.FingerprintAggregator;
import com.weizy.autofix.signal.SlsErrorPuller;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * 钉钉诊断卡片(markdown)构建。
 *
 * 钉钉 markdown 渲染约束(实测):
 * 1. 单个 \n 不换行, 行尾必须两空格;
 * 2. 不支持代码块/行内代码, 复制消息拿到的是渲染后文本;
 * 3. 有序列表被引用块打断后会错乱(2.变0.), 用手动序号;
 * 4. 正文成对 * 会被解析为斜体吞掉(count(*)变count()), 正文用全角＊;
 *    修复工单是复制粘贴用途, SQL 只给特征摘要, 全文走本地报告(保真)。
 */
@Component
public class CardBuilder {

    private static final int MAX_CARD_CHARS = 5500;
    /** 行尾两空格 = 钉钉换行 */
    private static final String BR = "  \n";

    public String build(String afNo, FingerprintAggregator.AggregatedError agg,
                        CodeContext ctx, Optional<LlmDiagnosis> diagnosis, String reportPath) {
        var e = agg.getLast();
        StringBuilder sb = new StringBuilder();

        sb.append("### AutoFix 诊断 #").append(afNo).append('\n');
        sb.append("**服务**: ").append(escapeCard(e.getLogstore()))
                .append(" | **环境**: ").append(escapeCard(agg.envLabel())).append(BR);
        sb.append("**异常**: ").append(shortClassName(e.getExceptionType())).append(BR);
        sb.append("**位置**: ").append(escapeCard(e.location())).append(BR);
        sb.append("**频次**: ").append(agg.getCount()).append("次 (")
                .append(SlsErrorPuller.format(agg.getFirstSeen())).append(" ~ ")
                .append(SlsErrorPuller.format(agg.getLastSeen())).append(")").append(BR);
        if (e.getLogId() != null) {
            sb.append("**logId**: ").append(e.getLogId()).append(BR);
        }

        // 根因
        sb.append('\n').append("#### 根因分析");
        if (diagnosis.isPresent()) {
            LlmDiagnosis d = diagnosis.get();
            sb.append(" (置信度: ").append(d.confidenceLabel()).append(", 代码上下文已核对)").append('\n');
            sb.append(escapeCard(SlsErrorPuller.truncate(d.getRootCause(), 400))).append(BR);
        } else {
            sb.append(" (LLM 未产出, 纯证据卡, 请人工分析)").append('\n');
            if (e.getExceptionMsg() != null) {
                sb.append(escapeCard(SlsErrorPuller.truncate(e.getExceptionMsg(), 200))).append(BR);
            }
        }

        // 建议方案(手动序号, 避免钉钉有序列表被引用块打断后错乱)
        if (diagnosis.isPresent() && !diagnosis.get().getSuggestions().isEmpty()) {
            sb.append('\n').append("#### 建议方案").append('\n');
            int i = 1;
            for (LlmDiagnosis.Suggestion s : diagnosis.get().getSuggestions()) {
                sb.append("**方案").append(i++).append(" [").append(s.typeLabel()).append("]** ")
                        .append(escapeCard(SlsErrorPuller.truncate(s.getDescription(), 200))).append(BR);
                if (s.getPatch() != null && !s.getPatch().isBlank()) {
                    String patch = SlsErrorPuller.truncate(s.getPatch(), 300).replace("\n", " ");
                    sb.append("> ").append(escapeCard(patch)).append(BR);
                }
            }
        }

        // 修复工单(自包含, 粘贴到 Qoder 即可开工; SQL 只给特征, 全文走报告保真)
        sb.append('\n').append("#### 修复工单 (复制以下整段到项目 Qoder 会话)").append('\n');
        sb.append(buildTicket(afNo, agg, ctx, diagnosis, reportPath)).append(BR);

        sb.append('\n').append("完整报告(SQL全文与代码切片): ")
                .append(reportPath).append(BR);
        sb.append("误报请群内回复: ").append(afNo).append(" 误报");

        String card = sb.toString();
        if (card.length() > MAX_CARD_CHARS) {
            card = card.substring(0, MAX_CARD_CHARS) + "\n...(超长截断, 见完整报告)";
        }
        return card;
    }

    /** 自包含修复工单: Qoder 会话无需额外上下文即可执行 */
    String buildTicket(String afNo, FingerprintAggregator.AggregatedError agg,
                       CodeContext ctx, Optional<LlmDiagnosis> diagnosis, String reportPath) {
        var e = agg.getLast();
        StringBuilder t = new StringBuilder();
        t.append("> 【修复工单 ").append(afNo).append("】").append(BR);
        t.append("> 仓库: ").append(ctx.getRepoName() != null ? ctx.getRepoName() : e.getLogstore())
                .append(" (完整上下文见报告: ").append(reportPath).append(")").append(BR);
        t.append("> 目标: ").append(e.location()).append(" (按方法名定位, 勿依赖行号)").append(BR);
        t.append("> 链路: ");
        if (agg.callChain().isEmpty()) {
            t.append("(无业务帧, 从日志位置入手)");
        } else {
            t.append(String.join(" -> ", shortenFrames(agg)));
        }
        t.append(BR);
        t.append("> 问题: ").append(shortClassName(e.getExceptionType()));
        if (diagnosis.isPresent()) {
            t.append(" | ").append(escapeCard(SlsErrorPuller.truncate(
                    diagnosis.get().getSummary() != null ? diagnosis.get().getSummary() : diagnosis.get().getRootCause(), 100)));
        }
        t.append(BR);
        if (ctx.getSqlText() != null && !ctx.getSqlText().isBlank()) {
            // SQL 不入卡片(钉钉渲染会吞*且复制不保真), 给表名特征 + 报告指引
            t.append("> SQL特征: 涉及表 ").append(sqlTables(ctx.getSqlText()))
                    .append(" (全文在报告文件中, 修复时先读报告)").append(BR);
        }
        t.append("> 约束: 仅处理该问题相关代码; 不得改变业务语义; 涉及索引/DDL需附 ALGORITHM 与回滚语句").append(BR);
        t.append("> 验证: 修改后 mvn compile 通过并展示 diff; 提交格式 fix(xxx): 描述 + JIRA号");
        return t.toString();
    }

    /** 提取 SQL 里的表名清单(卡片导航用, 不承载 SQL 全文) */
    static String sqlTables(String sql) {
        List<String> tables = new ArrayList<>();
        String lower = sql.toLowerCase();
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("(?:from|join)\\s+([a-z_][a-z0-9_]*)").matcher(lower);
        while (m.find()) {
            String tb = m.group(1);
            if (!tables.contains(tb)) {
                tables.add(tb);
            }
        }
        return tables.isEmpty() ? "(见报告)" : String.join(", ", tables);
    }

    private List<String> shortenFrames(FingerprintAggregator.AggregatedError agg) {
        List<String> out = new ArrayList<>();
        for (String f : agg.callChain()) {
            String m = f.contains("(") ? f.substring(0, f.indexOf('(')) : f;
            String[] parts = m.split("\\.");
            String cls = parts[parts.length - 2];
            out.add(cls + "#" + parts[parts.length - 1]);
        }
        return out;
    }

    static String shortClassName(String fqcn) {
        if (fqcn == null) {
            return "Unknown";
        }
        int p = fqcn.lastIndexOf('.');
        return p < 0 ? fqcn : fqcn.substring(p + 1);
    }

    /** 卡片正文转义: [] 换中文括号, 成对 * 换全角＊(防斜体吞字); 工单/报告不走此方法(复制保真) */
    static String escapeCard(String s) {
        if (s == null || s.isEmpty()) {
            return "";
        }
        return s.replace("[", "（").replace("]", "）").replace("*", "＊");
    }
}
