package com.weizy.autofix.llm;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.Data;

import java.util.Locale;
import java.util.Set;

/**
 * 豁免工单定向复查的 LLM 结构化结论。
 *
 * 与 {@link LlmDiagnosis} 的区别: 诊断回答"这条错误怎么修", 复查回答"这条历史问题现在是否还在"。
 * 因此这里没有 patch 字段——复查通道默认只读, 不产出也不应用补丁。
 */
@Data
@JsonIgnoreProperties(ignoreUnknown = true)
public class RecheckVerdict {

    private static final Set<String> VERDICTS = Set.of(
            "STILL_PRESENT", "LIKELY_FIXED", "NO_RECENT_HITS", "INSUFFICIENT_EVIDENCE");
    private static final Set<String> ACTIONS = Set.of(
            "KEEP_EXEMPT", "MARK_RESOLVED", "REOPEN", "DISABLE_RULE", "MANUAL_REVIEW");

    /** STILL_PRESENT | LIKELY_FIXED | NO_RECENT_HITS | INSUFFICIENT_EVIDENCE */
    private String verdict;
    /** 中文判定理由, 必须引用最近命中数/代码证据, 不得只给结论 */
    private String reason;
    /** KEEP_EXEMPT | MARK_RESOLVED | REOPEN | DISABLE_RULE | MANUAL_REVIEW */
    @JsonProperty("recommended_action")
    private String recommendedAction;
    /** high | medium | low */
    private String confidence;

    public boolean valid() {
        return verdict != null && !verdict.isBlank();
    }

    public String verdictLabel() {
        String v = upper(verdict);
        return VERDICTS.contains(v) ? v : "INSUFFICIENT_EVIDENCE";
    }

    public String actionLabel() {
        String a = upper(recommendedAction);
        return ACTIONS.contains(a) ? a : "MANUAL_REVIEW";
    }

    public String confidenceLabel() {
        String c = upper(confidence);
        if (c.startsWith("HIGH") || c.contains("高")) {
            return "high";
        }
        if (c.startsWith("MEDIUM") || c.contains("中")) {
            return "medium";
        }
        return "low";
    }

    private static String upper(String s) {
        return s == null ? "" : s.trim().toUpperCase(Locale.ROOT);
    }
}