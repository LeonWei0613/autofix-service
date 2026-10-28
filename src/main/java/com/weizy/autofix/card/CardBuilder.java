package com.weizy.autofix.card;

import com.weizy.autofix.common.AdminBase;
import com.weizy.autofix.context.CodeContext;
import com.weizy.autofix.context.CodeContextProvider;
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
 * 钉钉 markdown 的渲染约束(换行/转义/长度)统一走 {@link DingMarkdown},
 * 汇总卡共用同一份 —— 那些约束违反后不报错、只是渲染错乱, 两处各写一份迟早会分叉。
 */
@Component
public class CardBuilder {

    /** 行尾两空格 = 钉钉换行 */
    private static final String BR = DingMarkdown.BR;
    /** 卡片上最多列几张表: 再多也读不完, 全文在报告里 */
    private static final int MAX_TABLES_ON_CARD = 20;

    private final AdminBase adminBase;

    public CardBuilder(AdminBase adminBase) {
        this.adminBase = adminBase;
    }

    public String build(String afNo, FingerprintAggregator.AggregatedError agg,
                        CodeContext ctx, Optional<LlmDiagnosis> diagnosis, String reportPath) {
        return build(afNo, agg, ctx, diagnosis, reportPath, null);
    }

    /**
     * @param statusLine 状态提示行(null/空则不显示)。
     *                   回答"这是第几次提醒""是不是复发" —— 群里同一张卡片第三次出现时,
     *                   一个显式的"第 3 次提醒"比一模一样的内容更能推动人去处理。
     */
    public String build(String afNo, FingerprintAggregator.AggregatedError agg,
                        CodeContext ctx, Optional<LlmDiagnosis> diagnosis, String reportPath,
                        String statusLine) {
        var e = agg.getLast();
        StringBuilder sb = new StringBuilder();

        sb.append("### AutoFix 诊断 #").append(afNo).append('\n');
        if (statusLine != null && !statusLine.isBlank()) {
            // 末尾必须空行(两个 \n), 不能用 BR:
            // markdown 的 lazy continuation 会把引用块之后"不以 > 开头且非空行"的内容
            // 当作引用的延续, 于是 **服务** 那一行会被吞进灰底引用框里, 和状态提示挤成一团。
            sb.append("> ").append(escapeCard(statusLine)).append("\n\n");
        }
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
            String msg = e.getExceptionMsg();
            // 线上 NPE 的 exceptionMsg 往往就是字面 "null"(logback 打成 NullPointerException: null),
            // 原样印到卡片上既没信息量, 又会让人以为是这张卡自己渲染出了 bug
            boolean useless = msg == null || msg.isBlank() || "null".equalsIgnoreCase(msg.trim());
            sb.append(useless ? "(异常未携带有效消息, 请看下方堆栈与代码切片)"
                    : escapeCard(SlsErrorPuller.truncate(msg, 200))).append(BR);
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
        // 不能写"群内回复 误报": webhook 自定义机器人收不到群消息, 那样写等于让人做一件没有效果的事。
        // 改成本机真能跑通的一条命令(服务在 localhost, 群里其他人 curl 不到, 这是当前部署形态的硬限制)
        sb.append("标记状态(本机): curl -X POST '")
                .append(adminBase.admin(afNo + "/status?to=RESOLVED")).append("'").append(BR);
        sb.append("可选 to: FIXING(处理中) RESOLVED(已解决) IGNORED(误报) EXEMPTED(豁免不治理)");

        String card = sb.toString();
        return DingMarkdown.fit(card);
    }

    /** 自包含修复工单: Qoder 会话无需额外上下文即可执行 */
    String buildTicket(String afNo, FingerprintAggregator.AggregatedError agg,
                       CodeContext ctx, Optional<LlmDiagnosis> diagnosis, String reportPath) {
        var e = agg.getLast();
        StringBuilder t = new StringBuilder();
        t.append("> 【修复工单 ").append(afNo).append("】").append(BR);
        t.append("> 仓库: ").append(ctx.getRepoName() != null ? ctx.getRepoName() : e.getLogstore())
                .append(" (完整上下文见报告: ").append(reportPath).append(")").append(BR);
        // 线上未必跑 master: 把实际对上的引用写进工单, 执行方先切到同一版本再改
        if (ctx.getGitVersion() != null) {
            t.append("> 线上代码版本: ").append(escapeCard(ctx.getGitVersion()))
                    .append(ctx.isLineVerified() ? " (堆栈行号已对上)" : " (⚠行号未对上, 仅近似)")
                    .append(BR);
        }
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

    /**
     * 提取 SQL 里的表名清单(卡片导航用, 不承载 SQL 全文)。
     * 委托 CodeContextProvider.extractTables: 此处曾自带一份正则, 与上下文/豁免规则那份
     * 大小写与数量上限都不一致, 会出现"卡片上列的表和豁免规则匹的表对不上"。
     */
    static String sqlTables(String sql) {
        List<String> tables = CodeContextProvider.extractTables(sql, MAX_TABLES_ON_CARD);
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

    /** 卡片正文转义(委托 DingMarkdown); 工单/报告不走此方法(复制保真) */
    static String escapeCard(String s) {
        return DingMarkdown.escape(s);
    }
}
