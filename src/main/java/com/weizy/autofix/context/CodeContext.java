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
    /** 上下文总字符数(用于 token 控制) */
    private int totalChars;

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
