package com.weizy.autofix.review;

import com.weizy.autofix.llm.LlmClient;
import com.weizy.autofix.llm.LlmReview;
import com.weizy.autofix.patch.WorktreeContext;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.Optional;

/**
 * 四要素对照自审门禁(DiffChecklistGate): LLM 按 checklist 三问裁定补丁。
 *
 * LLM 不可用时的取向: **降级通过**而非失败——基础设施故障(key 失效/网络断)
 * 不是补丁的问题, 让它挡补丁会把"每次 LLM 抖动"放大成"所有补丁转人工";
 * 编译/单测/安全扫描三个机器 gate 仍在兜底。降级事实进 findings,
 * 报告里可见(这条 MR 的自审是缺位的), 人合入时知道少了哪道证据。
 *
 * 注意与 SecurityScanGate 的分工: 这里管"补丁是否忠于诊断"(语义层),
 * 那里管"补丁是否引入危险"(模式层); 语义问题可修订, 安全问题直接红线。
 */
@Slf4j
@Component
public class DiffChecklistGate implements Gate {

    private final LlmClient llmClient;

    public DiffChecklistGate(LlmClient llmClient) {
        this.llmClient = llmClient;
    }

    @Override
    public String name() {
        return "diff-checklist";
    }

    @Override
    public GateResult run(WorktreeContext ctx) {
        Optional<LlmReview> review = llmClient.reviewPatch(ctx);
        if (review.isEmpty()) {
            return GateResult.passWithNote("LLM 自审不可用(降级): 本轮缺四要素对照证据, 依赖编译/单测/安全扫描三 gate");
        }
        LlmReview r = review.get();
        if (r.isPassed()) {
            return GateResult.pass();
        }
        // findings 为空的 passed=false 是"裁不可判": 按降级通过处理会绕过 LLM 的否决,
        // 按失败处理又没有证据进修订轮——记一条占位证据让它走修订(修订 prompt 会要求给出依据)
        if (r.getFindings() == null || r.getFindings().isEmpty()) {
            return GateResult.failOne("LLM 否决但未给出具体发现(自审置信度 " + r.confidenceLabel() + ")");
        }
        return GateResult.fail(r.getFindings());
    }
}
