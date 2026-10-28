package com.weizy.autofix.llm;

import com.weizy.autofix.context.CodeContext;
import com.weizy.autofix.signal.FingerprintAggregator;
import com.weizy.autofix.signal.SlsErrorPuller;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 诊断 prompt 构造: 错误证据 + 本地代码切片 + SQL + 堆栈链 -> 结构化输入。
 */
@Component
public class DiagnosisPromptBuilder {

    public static final String SYSTEM_PROMPT = """
            你是一名资深 Java 后端线上问题诊断专家(领域: Spring Boot + MyBatis + MySQL + Redis + Thrift/Dubbo 微服务)。
            你会收到一条真实线上 ERROR 的完整证据(日志/堆栈/SQL)以及从代码仓库提取的**真实代码切片**(非猜测)。

            你的任务: 基于证据与代码做根因分析, 并给出可执行的修复建议。

            输出要求(严格遵守):
            1. 只输出一个 JSON 对象, 不要输出任何其他文字、不要 markdown 围栏。
            2. JSON 字段:
               - "root_cause": string, 根因分析(中文, 150字内, 引用关键类/方法/SQL特征即可,
                 禁止复述SQL全文或完整堆栈——卡片渲染会截断且易被渲染层破坏)
               - "confidence": "high"|"medium"|"low" (依据证据充分度自评)
               - "summary": string, 一句话结论(30字内)
               - "suggestions": 数组, 每项:
                 { "type": "SQL"|"CODE"|"CONFIG"|"OTHER",
                   "description": string, 中文, 修复思路与影响面说明,
                   "patch": string, 建议代码/DDL/SQL文本(可为空字符串); patch 仅为建议, 不是已验证产物 }
            3. 约束: 不得建议直接修改生产数据; 涉及资金/处方/用户凭证的场景必须标注需人工评审;
               patch 中不得包含写库 DML; 若证据不足以定位根因, confidence 给 low 并说明缺什么证据。
            4. 索引建议规范: 若输入包含"表元数据(dgate 实查, 权威)"块, 索引建议**必须先与真实索引清单核对**:
               不得建议与现有索引等价的索引; 指出该表缺哪些过滤列的索引时以清单为准(清单没有才是缺);
               复合索引列序遵循"驱动表 WHERE 等值列在前, JOIN 列仅在被驱动表评估";
               一律标注"候选方案, 须 EXPLAIN 验证后执行"。无元数据块时保守给方向不给具体 DDL。
            5. 配置建议规范: 只允许建议代码上下文中实际出现的技术栈组件的配置
               (如项目用 Druid 就不得给 Hikari 配置), 不确定组件时改为"需先核实连接池类型"。
            """;

    public String buildUserPrompt(FingerprintAggregator.AggregatedError agg, CodeContext ctx) {
        StringBuilder sb = new StringBuilder();
        var e = agg.getLast();

        sb.append("## 错误证据\n");
        sb.append("- 服务: ").append(e.getLogstore()).append('\n');
        sb.append("- 环境: ").append(agg.envLabel()).append('\n');
        sb.append("- 发生频次: ").append(agg.getCount()).append("次, 首次 ")
                .append(SlsErrorPuller.format(agg.getFirstSeen()))
                .append(", 最近 ").append(SlsErrorPuller.format(agg.getLastSeen())).append('\n');
        sb.append("- 异常: ").append(e.getExceptionType()).append('\n');
        sb.append("- 位置: ").append(e.location()).append('\n');
        if (e.getLogId() != null) {
            sb.append("- logId: ").append(e.getLogId()).append('\n');
        }
        if (e.getExceptionMsg() != null) {
            sb.append("- 异常消息: ").append(SlsErrorPuller.truncate(e.getExceptionMsg(), 300)).append('\n');
        }
        if (e.getMessage() != null) {
            sb.append("- 日志首行: ").append(SlsErrorPuller.truncate(e.getMessage(), 300)).append('\n');
        }

        sb.append("\n## 业务堆栈帧(调用顺序)\n");
        if (agg.callChain().isEmpty()) {
            sb.append("(无业务帧)\n");
        } else {
            agg.callChain().forEach(f -> sb.append("- ").append(f).append('\n'));
        }

        if (ctx.getSqlText() != null && !ctx.getSqlText().isBlank()) {
            sb.append("\n## 出错 SQL(日志原文提取)\n").append(ctx.getSqlText()).append('\n');
        }

        List<CodeContext.TableMeta> metas = nullSafe(ctx.getTableMetas());
        if (!metas.isEmpty()) {
            sb.append("\n## 表元数据(dgate 实查, 权威——索引建议必须以此清单核对)\n");
            for (CodeContext.TableMeta t : metas) {
                sb.append("### ");
                if (t.getDatabase() != null && !t.getDatabase().isBlank()) {
                    sb.append(t.getDatabase()).append('.');
                }
                sb.append(t.getTableName());
                if (t.getDescription() != null && !t.getDescription().isBlank()) {
                    sb.append("(").append(t.getDescription()).append(")");
                }
                sb.append(": ");
                if (t.getNumRows() != null) {
                    sb.append("约").append(t.getNumRows()).append("行 ");
                }
                if (t.getDataMb() != null) {
                    sb.append("数据").append(t.getDataMb()).append("MB");
                }
                sb.append('\n');
                List<String> indexes = nullSafe(t.getIndexes());
                sb.append("现有索引 ").append(indexes.size()).append("个:\n");
                for (String idx : indexes) {
                    sb.append("- ").append(idx).append('\n');
                }
            }
        }

        sb.append("\n## 代码上下文(来自本地仓库真实代码切片");
        if (ctx.getGitVersion() != null) {
            sb.append(", 代码版本: ").append(ctx.getGitVersion());
            sb.append(ctx.isLineVerified()
                    ? ", 堆栈行号已与该版本对上"
                    : ", ⚠ 堆栈行号未对上——代码版本可能与线上不一致, 按方法名与语义定位, 结论里不要引用具体行号");
        }
        sb.append(")\n");
        if (ctx.getRepoName() != null) {
            sb.append("仓库: ").append(ctx.getRepoName()).append('\n');
        }
        List<CodeContext.CodeSlice> slices = nullSafe(ctx.getSlices());
        if (slices.isEmpty()) {
            sb.append("(未提取到代码切片, 仅基于日志证据分析)\n");
        } else {
            for (CodeContext.CodeSlice s : slices) {
                sb.append("\n### ").append(s.getClassName()).append('#')
                        .append(s.getMethodName())
                        .append(" (").append(s.getFile()).append(" 从第 ").append(s.getStartLine()).append(" 行起)\n");
                sb.append("```java\n").append(s.getCode()).append("```\n");
            }
        }

        sb.append("\n请按 system 要求输出 JSON。");
        return sb.toString();
    }

    /** 上游 builder 未显式 set 时集合可能为 null, 统一兜底为空集合(不允许 NPE 中断诊断) */
    private static <T> List<T> nullSafe(List<T> list) {
        return list == null ? List.of() : list;
    }
}
