package com.weizy.autofix.llm;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.Data;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * LLM 诊断结构化结果(严格 JSON 输出解析)。
 */
@Data
@JsonIgnoreProperties(ignoreUnknown = true)
public class LlmDiagnosis {

    /** LLM 输出 JSON 为 snake_case(root_cause), 必须显式映射 */
    @JsonProperty("root_cause")
    private String rootCause;
    /** 四要素之二: 影响范围(哪些功能/接口/表受影响, 不修的后果) */
    @JsonProperty("impact_scope")
    private String impactScope;
    /** 四要素之三: 修复定义(改成什么样、分几步, 能直接指导改码) */
    @JsonProperty("fix_definition")
    private String fixDefinition;
    /** 四要素之四: 防扩散策略(怎么验证不引入新问题、同类隐患点位) */
    @JsonProperty("anti_regression")
    private String antiRegression;
    /** high | medium | low */
    private String confidence;
    /**
     * 问题类别(分级判定信号): NPE | LOGIC | CONTRACT | CONCURRENCY | BUSINESS | SECURITY | DATA | UNKNOWN。
     * 向后兼容: 旧报告/模型未输出该字段时为 null, categoryLabel() 回落 UNKNOWN(保守转人工)。
     */
    private String category;
    private String summary;
    /**
     * 首选修复的 unified diff(V2.2 PatchGenerator 的输入; 格式契约见 system prompt 第 7 条)。
     * 空字符串 = 只出诊断不出补丁; 非 diff 文本会被格式门禁判 ABORTED。
     */
    private String patch;

    private List<Suggestion> suggestions = new ArrayList<>();

    @Data
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class Suggestion {
        /** SQL | CODE | CONFIG | OTHER */
        private String type;
        private String description;
        /** 建议 patch 文本(diff 或代码片段), 仅为建议不落盘 */
        private String patch;

        public String typeLabel() {
            if (type == null) {
                return "OTHER";
            }
            return type.toUpperCase(Locale.ROOT);
        }
    }

    public boolean valid() {
        return rootCause != null && !rootCause.isBlank();
    }

    /**
     * 是否具备进入补丁流程的资格(V2.2 PatchGenerator 消费; V2.1 只定义)。
     * 置信度数值化 high=0.9 / medium=0.7 / low=0.5, 阈值 0.6 ——
     * 即 low 整体降级为纯诊断, 不再生成补丁。
     */
    public boolean patchReady() {
        return !"low".equals(confidenceLabel());
    }

    /**
     * 类别归一化: 大写去空白; 不在已知集合内一律回落 UNKNOWN。
     * UNKNOWN 是保守默认——分级器对未知类别不自动交付(宁可误降不可误放)。
     */
    public String categoryLabel() {
        if (category == null || category.isBlank()) {
            return "UNKNOWN";
        }
        String c = category.trim().toUpperCase(Locale.ROOT);
        return switch (c) {
            case "NPE", "LOGIC", "CONTRACT", "CONCURRENCY", "BUSINESS", "SECURITY", "DATA" -> c;
            default -> "UNKNOWN";
        };
    }

    public String confidenceLabel() {
        if (confidence == null || confidence.isBlank()) {
            return "medium";
        }
        String c = confidence.toLowerCase();
        if (c.contains("高") || c.startsWith("high")) {
            return "high";
        }
        if (c.contains("低") || c.startsWith("low")) {
            return "low";
        }
        return "medium";
    }
}
