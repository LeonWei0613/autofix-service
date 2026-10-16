package com.weizy.autofix.context;

import lombok.Builder;
import lombok.Data;

import java.util.ArrayList;
import java.util.List;

/**
 * 错误对应的本地代码上下文(LLM 诊断输入)。
 * 全部内容只读自本地仓库工作副本, 不做任何 git 写操作。
 */
@Data
@Builder
public class CodeContext {
    private String repoName;
    private String repoPath;
    /** 本地 HEAD commit(近似, 行号可能漂移, 由工单指令按方法名兜底定位) */
    private String gitVersion;
    private List<CodeSlice> slices = new ArrayList<>();
    /** 日志提取的 SQL */
    private String sqlText;
    /** 业务堆栈帧(精简) */
    private List<String> stackFrames = new ArrayList<>();
    /** dgate 网关实查的表元数据(索引/行数/体积), LLM 诊断权威输入 */
    private List<TableMeta> tableMetas = new ArrayList<>();
    /** 上下文总字符数(用于 token 控制) */
    private int totalChars;

    /** 表元数据(dgate 实查) */
    @Data
    @Builder
    public static class TableMeta {
        private String tableName;
        private String description;
        private Long numRows;
        private Long dataMb;
        /** 索引摘要: "indexName(col1,col2)" 列表 */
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
    }
}
