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
    /** high | medium | low */
    private String confidence;
    private String summary;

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
