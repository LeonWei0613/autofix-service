package com.weizy.autofix.llm;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.Data;

import java.util.ArrayList;
import java.util.List;

/**
 * LLM 补丁自审结果(DiffChecklistGate 的输出契约)。
 *
 * 与 LlmDiagnosis 的区别: 这是"审查者"角色对**已生成补丁**的裁定,
 * 不是"诊断者"对问题的分析; 字段刻意少——审查只需要回答"过/不过/为什么"。
 */
@Data
@JsonIgnoreProperties(ignoreUnknown = true)
public class LlmReview {

    /** 补丁是否满足四要素对照(checklist 三问) */
    private boolean passed;

    /** 不通过的具体发现(每条须可定位: 引用补丁行/要素字段); 通过时可为空 */
    private List<String> findings = new ArrayList<>();

    /** high | medium | low: 自审结论自身的置信度 */
    private String confidence;

    public boolean valid() {
        return findings != null;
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
