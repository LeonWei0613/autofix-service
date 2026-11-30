package com.weizy.autofix.llm;

import com.weizy.autofix.context.CodeContext;
import com.weizy.autofix.ledger.Pattern;
import com.weizy.autofix.signal.FingerprintAggregator;
import com.weizy.autofix.signal.SlsErrorPuller;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Optional;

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
            2. JSON 字段(四要素 + patch 为 V2 闭环的固定契约, 字段名逐字对齐):
               - "root_cause": string, 根因分析(中文, 150字内, 引用关键类/方法/SQL特征即可,
                 禁止复述SQL全文或完整堆栈——卡片渲染会截断且易被渲染层破坏)
               - "impact_scope": string, 影响范围: 哪些功能/接口/表/数据流受此问题影响,
                 以及不修的后果(中文, 80字内)
               - "fix_definition": string, 修复定义: 改成什么样、分几步、每步动什么
                 (中文, 120字内, 要能直接指导改码)
               - "anti_regression": string, 防扩散策略: 怎么验证修复不引入新问题、
                 同类隐患还有哪些潜在点位(中文, 80字内)
               - "confidence": "high"|"medium"|"low" (依据证据充分度自评)
               - "category": 问题类别, 用于自动修复分级判定, 只能取以下之一:
                 "NPE"(空指针/缺判空, 防御性修复) | "LOGIC"(条件反了/边界错/缺去重/类型转换遗漏等单点逻辑缺陷) |
                 "CONTRACT"(根因涉及远程调用方/被调方隐含契约, 本地无法独立判断) |
                 "CONCURRENCY"(并发竞态/异步时序/多条件分支, 难以快速定位) |
                 "BUSINESS"(修复取决于业务规则: 金额精度取舍/状态机流转条件, 需业务 owner 确认) |
                 "SECURITY"(鉴权绕过/加密逻辑/密钥Token处理等安全敏感) |
                 "DATA"(表结构变更DDL/存量数据回刷等不可逆操作) | "UNKNOWN"(无法归类)。
                 拿不准时宁可给 CONTRACT/CONCURRENCY/BUSINESS/UNKNOWN, 不要为了走自动修复而硬填 NPE/LOGIC。
               - "summary": string, 一句话结论(30字内)
               - "patch": string, 首选修复的 **unified diff**(由 git apply 直接消费, 格式契约见第 7 条);
                 没有把握给出可应用的 diff 时填**空字符串**(退化为"只出诊断"), 禁止用自然语言或裸代码片段占位——
                 不合契约的 patch 会被格式门禁整条丢弃, 效果等于这条工单没出补丁
               - "suggestions": 数组, 每项:
                 { "type": "SQL"|"CODE"|"CONFIG"|"OTHER",
                   "description": string, 中文, 修复思路与影响面说明,
                   "patch": string, 建议代码/DDL/SQL文本(可为空字符串; 这一项是**给人看的自由文本**,
                   只用于报告与卡片渲染, 不受第 7 条 diff 契约约束) }
            3. 约束: 不得建议直接修改生产数据; 涉及资金/处方/用户凭证的场景必须标注需人工评审;
               patch 中不得包含写库 DML; 若证据不足以定位根因, confidence 给 low 并说明缺什么证据。
            4. 索引建议规范: 若输入包含"表元数据(dgate 实查, 权威)"块, 索引建议**必须先与真实索引清单核对**:
               不得建议与现有索引等价的索引; 指出该表缺哪些过滤列的索引时以清单为准(清单没有才是缺);
               复合索引列序遵循"驱动表 WHERE 等值列在前, JOIN 列仅在被驱动表评估";
               一律标注"候选方案, 须 EXPLAIN 验证后执行"。无元数据块时保守给方向不给具体 DDL。
            5. 配置建议规范: 只允许建议代码上下文中实际出现的技术栈组件的配置
               (如项目用 Druid 就不得给 Hikari 配置), 不确定组件时改为"需先核实连接池类型"。
            6. 历史模式参考规范: 输入包含"历史模式参考"块时, 优先**验证**其中的历史根因假设——
               证据支持则按它收敛结论并照实引用; 证据与之冲突必须以本次证据为准,
               并在 root_cause 末尾注明"与历史模式结论不符及差异点"。禁止不经证据比对直接照抄模板。
            7. patch 字段格式契约(unified diff): 顶层 patch 交给 git apply 消费, 格式不符即整条作废。
               - 每个改动文件一组文件头, 路径**逐字照抄**"代码上下文"切片标题里给出的仓库内相对路径:
                 不加仓库名、不加绝对路径前缀, 也**不得删掉任何一段**——多模块仓库的切片标题自带
                 模块目录前缀(形如 chat-service/src/main/java/...), 丢掉它 git apply 会报 does not exist:
                 --- a/<相对路径>
                 +++ b/<相对路径>
                 @@ -<原文件起始行>,<原块行数> +<新文件起始行>,<新块行数> @@
               - 行号推算: 切片标题写明"从第 N 行起", 即切片第 1 行 = 原文件第 N 行, 据此算 @@ 的起始行;
                 原块行数 = 上下文行数 + '-' 行数, 新块行数 = 上下文行数 + '+' 行数, 两个数必须与块内实际行数相符。
               - 上下文行(行首一个空格)必须从切片**逐字复制**(含缩进/制表符/中文注释), 改动点上下各留 3 行;
                 缩进的空格数要与切片**完全一致**(少一个空格就会让整条补丁被拒);
                 切片里的**空行也是上下文行**, 必须照样输出一行(行首一个空格, 后面什么都不写);
                 跳过它就会让上下文与文件对不上、整条补丁被拒(AF-20261106-425 第 6 次回放的实际死因);
                 **每个 @@ 块的最后一行必须是上下文行, 不能是 '+' 行**: 块尾缺上下文时 git apply 会整条拒绝
                 (只有改动正好落在文件末尾才例外)——2026-11-06 AF-20261106-425 的两个 hunk 全部因此被拒;
                 不得改写、重排、用省略号代替, 否则 git apply 会因上下文不匹配而失败。
               - 只改与根因直接相关的最小范围; 同文件多处改动写多个 @@ 块; 不要顺手重构、不要改无关格式。
               - 不得提交: .sql 文件 / DDL / 写库 DML / pom.xml 等构建文件(会被安全红线拦下)。
                 这类修复请把 SQL 与说明写进 suggestions[].patch, 顶层 patch 留空字符串。
               - patch 是 JSON 字符串: 内部换行必须转义成 \\n, 不得出现真实换行(否则整个 JSON 解析失败, 诊断作废)。
               - patch 值里的双引号与反斜杠同样必须转义: JSON 解析失败会连根因分析一起丢掉, 比不出补丁更糟。
               - 格式示例(取自多模块仓库: 路径首段 order-service 就是上面说的模块目录, 单模块仓库的切片
                 标题没这一段, 照抄不要自己补。每行行首的 ' ' / '-' / '+' 是 diff 的组成字符, 不是缩进; 示例本身的左侧排版缩进不要输出):
                 --- a/order-service/src/main/java/com/x/order/OrderServiceImpl.java
                 +++ b/order-service/src/main/java/com/x/order/OrderServiceImpl.java
                 @@ -40,8 +40,11 @@
                      @Override
                      public void submit(Order order) {
                          long start = System.currentTimeMillis();
                 -        mapper.insert(order);
                 -        log.info("submitted");
                 +        if (order == null) {
                 +            throw new IllegalArgumentException("order 不能为空");
                 +        }
                 +        mapper.insert(order);
                 +        log.info("submitted: {}", order.getId());
                          metrics.record("order.submit", System.currentTimeMillis() - start);
                          eventPublisher.publishEvent(new OrderSubmittedEvent(order.getId()));
                      }

            8. 请求上下文使用规范: 输入包含"同请求上下文"块时, 该块是按 logId 反查到的
               **同一次请求的真实生产日志**, 证据级别高于你对代码的推测:
               - **先看入参再看代码**: 若入参本身非法(空串、空数组、null、明显格式错),
                 根因应定为"入口未校验入参", 修复必须加在**入口层**(Controller 参数校验
                 或服务方法开头), 而不是在异常抛出的深处补判空——深处判空只消掉这一处症状,
                 同一个非法入参换条调用路径照样在别处炸;
               - 入参形如 {"x":[""]} 或 {"x":[]} 时, 那个空值**本身就是事实**,
                 不要当成"日志没记全"而忽略它;
               - 时间线用于区分"数据不存在"(根本没进到处理逻辑)与"处理中途失败"
                 (进到了但某步出错), 两者的修复位置完全不同;
               - 入参合法时才继续按代码逻辑找根因;
               - 块内标注"节选"时, **未列出的行不等于未执行**, 不要据此断言某段代码没跑。
            """;

    public String buildUserPrompt(FingerprintAggregator.AggregatedError agg, CodeContext ctx,
                                  Optional<Pattern> pattern) {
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

        // 请求上下文注入: 按 logId 反查到的同一次请求的入参与执行时间线。
        // 放在堆栈帧之后、历史模式/SQL/代码之前: 它属于证据层, 要让模型先建立
        // "这次请求到底传了什么"的事实, 再去看代码推测为什么出错。
        CodeContext.RequestContext rc = ctx.getRequestContext();
        if (rc != null) {
            sb.append("\n## 同请求上下文(按 logId 反查的生产日志, 与本次 ERROR 属同一次请求)\n");
            if (rc.getRequestMethod() != null || rc.getRequestUri() != null) {
                sb.append("- 请求: ");
                if (rc.getRequestMethod() != null) {
                    sb.append(rc.getRequestMethod()).append(' ');
                }
                sb.append(rc.getRequestUri() == null ? "(未提取到 URI)" : rc.getRequestUri()).append('\n');
            }
            // "没提取到"与"提取到空值"必须分开说: 后者({"orderId":[""]})往往就是根因,
            // 前者只是日志里没这一段。混为一谈会让模型把"未知"当成"空"或反过来
            if (rc.getRequestParam() != null) {
                sb.append("- 实际入参: ").append(rc.getRequestParam()).append('\n');
            } else {
                sb.append("- 实际入参: (该请求日志中未提取到, **不代表入参为空**)\n");
            }
            List<String> tl = nullSafe(rc.getTimeline());
            if (!tl.isEmpty()) {
                sb.append("- 执行时间线: 共 ").append(rc.getTotalLines()).append(" 行, 下列 ")
                        .append(tl.size()).append(" 行");
                if (rc.isTruncated()) {
                    sb.append("(节选, 未列出的行不等于未执行)");
                }
                sb.append('\n');
                for (String l : tl) {
                    sb.append("    ").append(l).append('\n');
                }
            }
            sb.append("- 用法: 入参非法时根因定在入口未校验, 修复加在入口层(system 第 8 条)\n");
        }

        // 模式命中注入: 历史结论供验证(不供照抄), 能把"从零推理"收敛为"验证已知假设",
        // 这是模式库唯一的消费点——没命中就没有这个块, prompt 结构完全不变
        pattern.ifPresent(p -> {
            sb.append("\n## 历史模式参考(模式库注入)\n");
            sb.append("- 模式: ").append(p.title()).append(" · ").append(p.label())
                    .append(" · 风险档 ").append(p.risk()).append('\n');
            if (!p.rootCauseTpl().isBlank()) {
                sb.append("- 历史根因假设: ").append(p.rootCauseTpl()).append('\n');
            }
            if (!p.fixTpl().isBlank()) {
                sb.append("- 历史修复思路: ").append(p.fixTpl()).append('\n');
            }
            sb.append("- 用法: 供验证参考, 证据冲突时以本次证据为准(system 第 6 条)\n");
        });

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
