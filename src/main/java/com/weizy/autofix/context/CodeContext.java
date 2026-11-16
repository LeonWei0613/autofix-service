package com.weizy.autofix.context;

import lombok.Builder;
import lombok.Data;

import java.util.ArrayList;
import java.util.List;

/**
 * 错误对应的本地代码上下文(LLM 诊断输入)。
 * 只读本地仓库(git 只读命令 + 文件读), 不做任何 git 写操作。
 *
 * 集合字段一律加 @Builder.Default: Lombok 的 @Builder 会忽略字段初始化表达式,
 * 未显式 set 时得到 null 而非空集合, 下游 isEmpty()/for-each 直接 NPE
 * (曾导致所有"无 SQL"的错误 100% 处理失败)。
 */
@Data
@Builder
public class CodeContext {
    private String repoName;
    private String repoPath;
    /** 代码切片来源的 git 引用与 commit(生产未必跑 master, 由行号证据择优) */
    private String gitVersion;
    /**
     * 堆栈行号是否在选定引用的方法体范围内落定。
     * true = 代码版本与线上运行版本一致; false = 仅近似, 行号/方法体可能漂移。
     */
    private boolean lineVerified;
    @Builder.Default
    private List<CodeSlice> slices = new ArrayList<>();
    /** 日志提取的 SQL */
    private String sqlText;
    /** 业务堆栈帧(精简) */
    @Builder.Default
    private List<String> stackFrames = new ArrayList<>();
    /** dgate 网关实查的表元数据(索引/行数/体积), LLM 诊断权威输入 */
    @Builder.Default
    private List<TableMeta> tableMetas = new ArrayList<>();
    /**
     * 同 logId 反查的请求上下文(linglu MCP 实查生产日志)。
     * 无 logId(定时任务/MQ/线程池) 或查不到时为 null, prompt 里整块不出现,
     * 行为与接入前逐字一致。不加 @Builder.Default: 它的"没有"就是 null,
     * 给个空对象反而会让下游误以为查到了但内容为空。
     */
    private RequestContext requestContext;
    /** 上下文总字符数(用于 token 控制) */
    private int totalChars;

    /**
     * 同一次请求的上下文。
     *
     * 存在的理由: ERROR 行只有异常与堆栈, 没有触发它的入参, 而根因常在入参里。
     * AF-20261109-335 的真因是客户端传了空 orderId, 但系统只看到 NumberFormatException,
     * 于是把补丁修在了 patientAge 的解析处——症状消了, 根因还在, 换个入口照样复现。
     */
    @Data
    @Builder
    public static class RequestContext {
        private String logId;
        /** 请求路径, 从 [begin] 行的 requestUri 提取; 拿不到时为 null */
        private String requestUri;
        /** 请求方法(GET/POST) */
        private String requestMethod;
        /**
         * 原始入参, 从 [begin] 行的 requestParam 提取。
         * **空串/空数组也是有效结论**(那恰恰是根因), 故用 null 区分"没提取到"与"提取到了空值"——
         * 两者对诊断的意义完全相反, 不能混为一谈。
         */
        private String requestParam;
        /** 精简时间线: 每行 "HH:mm:ss.SSS 文件:行号 消息摘要" */
        @Builder.Default
        private List<String> timeline = new ArrayList<>();
        /** 该 logId 在窗口内的日志总行数(linglu 返回的"共 N 条") */
        private int totalLines;
        /** 时间线是否因预算被裁剪(要在 prompt 里明说, 否则 LLM 会把不完整当成完整) */
        private boolean truncated;
        /** 本次反查耗时(ms): 这一步是给诊断链路加的额外延迟, 必须可观测 */
        private long elapsedMs;
    }

    /** 表元数据(dgate 实查) */
    @Data
    @Builder
    public static class TableMeta {
        private String tableName;
        /** 实际命中的库名(候选库序自动定位的结果), 跳库时避免张冠李戴 */
        private String database;
        private String description;
        private Long numRows;
        private Long dataMb;
        /** 索引摘要: "indexName(col1,col2)" 列表 */
        @Builder.Default
        private List<String> indexes = new ArrayList<>();
    }

    @Data
    @Builder
    public static class CodeSlice {
        /** 简名, 如 NotifyUnReceiveHerbOrderTask */
        private String className;
        /** 仓库内相对路径 */
        private String file;
        private String methodName;
        private int startLine;
        private String code;
        /** 堆栈行号落在本切片行区间内(证明代码版本与线上一致) */
        private boolean lineMatched;
    }
}
