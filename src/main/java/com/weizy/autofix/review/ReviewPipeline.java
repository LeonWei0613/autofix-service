package com.weizy.autofix.review;

import com.weizy.autofix.llm.LlmClient;
import com.weizy.autofix.patch.PatchApplier;
import com.weizy.autofix.patch.PatchGenerator;
import com.weizy.autofix.patch.WorktreeContext;
import com.weizy.autofix.patch.WorktreeManager;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * 多轮审查状态机(V2.2 核心, 方案决策 4)。
 *
 * 两条本质护栏:
 * ① 无新证据终止——修订轮必须产生**新的可判定证据**(新编译错误/新失败测试/新自审发现),
 *   同一句 finding 连续两轮 = 空转, 立即终止; "让 LLM 再看一遍"不是证据。
 * ② 轮数上限(默认 5)是成本护栏, 只兜底防失控, 不该成为常态出口。
 *
 * 通过条件(AND): 无新证据连续 2 轮(即连续两轮全绿) + 全 gate 绿 + 诊断 confidence ≥ high。
 * confidence 不到 high 即使全绿也 REVIEW_FAILED——这是方案刻意的保守取向:
 * 半自动的价值在"省人工改码", 不在"强行出 MR"; 模型自己都没把握的修复转人工。
 *
 * 修订路径: findings -> LLM 修订(完整 diff) -> worktree 重置 -> 重新 apply -> 下一轮。
 * 修订产物必须重新过 PatchGenerator 全套校验(git apply --check): 修订不豁免任何门禁。
 */
@Slf4j
@Component
public class ReviewPipeline {

    private final List<Gate> gates;
    private final LlmClient llmClient;
    private final WorktreeManager worktrees;
    private final PatchApplier applier;

    /** Spring 注入全部 Gate 实现; 手工构造(测试)可传任意 gate 组合 */
    public ReviewPipeline(List<Gate> gates, LlmClient llmClient,
                          WorktreeManager worktrees, PatchApplier applier) {
        this.gates = gates;
        this.llmClient = llmClient;
        this.worktrees = worktrees;
        this.applier = applier;
    }

    /**
     * @param maxRounds 轮数上限(调用方从配置取; /admin review 可覆盖)
     * @return status: PASSED / REVIEW_FAILED / REDLINE(安全红线, 与失败区分——转人工理由不同)
     */
    public ReviewOutcome review(WorktreeContext ctx, int maxRounds) {
        List<String> evidenceLog = new ArrayList<>();
        RoundResult prev = null;
        int greenStreak = 0;   // 连续全绿轮数(通过条件之一)
        int flatStreak = 0;    // 同一失败集合连续出现的轮数(空转检测)
        String currentPatch = ctx.patchText();

        for (int round = 1; round <= maxRounds; round++) {
            RoundResult r = runGates(ctx);
            evidenceLog.add("第 " + round + " 轮: " + r.summary());
            r.allFindings().forEach(f -> evidenceLog.add("  - " + f));

            if (r.anyRedline()) {
                log.warn("[{}] 第 {} 轮触发安全红线, 终止转人工: {}", ctx.afNo(), round, r.allFindings());
                return outcome(ctx, ReviewStatus.REDLINE, round, evidenceLog, currentPatch, "安全红线: " + r.allFindings().get(0));
            }
            if (r.allPassed()) {
                greenStreak++;
                // 连续两轮全绿 + 置信度达标 = 通过。首轮绿还要再空跑一轮确认稳定性
                // (首轮绿可能是修订刚好碰巧过了, 第二轮无新证据才说明结论稳定)
                if (greenStreak >= 2) {
                    if ("high".equals(ctx.diagnosis().confidenceLabel())) {
                        return outcome(ctx, ReviewStatus.PASSED, round, evidenceLog, currentPatch, null);
                    }
                    return outcome(ctx, ReviewStatus.REVIEW_FAILED, round, evidenceLog, currentPatch,
                            "全 gate 绿但诊断置信度为 " + ctx.diagnosis().confidenceLabel() + "(需 high), 按保守规则转人工");
                }
                // 只绿了一轮: 再跑一轮确认(不加 token 成本, gate 都是机器判定)
                prev = r;
                continue;
            }

            greenStreak = 0;
            // 空转检测: 与上一轮失败集合完全相同 = 修订没有产生新证据
            boolean newEvidence = r.hasNewEvidence(prev);
            if (!newEvidence) {
                flatStreak++;
                if (flatStreak >= 2) {
                    return outcome(ctx, ReviewStatus.REVIEW_FAILED, round, evidenceLog, currentPatch,
                            "同一失败连续 " + flatStreak + " 轮未收敛(空转终止)");
                }
            } else {
                flatStreak = 0;
            }

            // 修订轮: findings 喂回 LLM 要完整 diff
            Optional<String> revised = llmClient.revisePatch(ctx, r.allFindings());
            if (revised.isEmpty()) {
                return outcome(ctx, ReviewStatus.REVIEW_FAILED, round, evidenceLog, currentPatch,
                        "LLM 拒绝/无法修订(发现不可自动修复)");
            }
            // 修订产物重过全套格式门禁: 修订不豁免任何门禁
            String stripped = PatchGenerator.stripCodeFence(revised.get());
            if (!PatchGenerator.looksLikeDiff(stripped)) {
                return outcome(ctx, ReviewStatus.REVIEW_FAILED, round, evidenceLog, currentPatch,
                        "LLM 修订输出不是合法 unified diff(硬凑防线的兜底)");
            }
            if (!worktrees.reset(ctx.worktree())) {
                return outcome(ctx, ReviewStatus.REVIEW_FAILED, round, evidenceLog, currentPatch,
                        "worktree 重置失败(无法重新应用修订)");
            }
            String applyErr = applier.apply(ctx.worktree(), stripped);
            if (applyErr != null) {
                return outcome(ctx, ReviewStatus.REVIEW_FAILED, round, evidenceLog, currentPatch,
                        "修订补丁应用失败: " + applyErr);
            }
            currentPatch = stripped;
            ctx = new WorktreeContext(ctx.afNo(), ctx.service(), ctx.repoPath(), ctx.worktree(), currentPatch, ctx.diagnosis());
            evidenceLog.add("  - 已应用第 " + round + " 轮修订补丁, 进入下一轮审查");
            prev = r;
        }
        return outcome(ctx, ReviewStatus.REVIEW_FAILED, maxRounds, evidenceLog, currentPatch,
                "轮数达上限 " + maxRounds + "(成本护栏终止)");
    }

    /**
     * 单轮 gate 链验证(不走状态机、不修订): 人工重审存量补丁用。
     * 回答的是"现在的补丁过不过"而不是"要不要发 MR"——修订是自动修复的动作,
     * 人工重验若走修订, 修订后的内容与已推分支不一致, 反而制造"审查过了但
     * 分支里不是这个"的假一致。要继续修走人工接手(escalate)。
     */
    public RoundResult verifyOnce(WorktreeContext ctx) {
        return runGates(ctx);
    }

    private RoundResult runGates(WorktreeContext ctx) {
        List<String> names = new ArrayList<>();
        List<GateResult> rs = new ArrayList<>();
        for (Gate g : gates) {
            names.add(g.name());
            try {
                rs.add(g.run(ctx));
            } catch (Exception ex) {
                // gate 内部异常按该 gate 失败处理: 放行不可接受, 但一个 gate 崩不该炸掉整条链
                log.error("[{}] gate {} 执行异常: {}", ctx.afNo(), g.name(), ex.getMessage(), ex);
                rs.add(GateResult.failOne("gate 执行异常: " + ex.getMessage()));
            }
        }
        return RoundResult.of(names, rs);
    }

    private ReviewOutcome outcome(WorktreeContext ctx, ReviewStatus status, int rounds,
                                  List<String> evidence, String patch, String reason) {
        return new ReviewOutcome(status, rounds, List.copyOf(evidence), patch, reason);
    }

    public enum ReviewStatus {PASSED, REVIEW_FAILED, REDLINE}

    /**
     * @param patch 审查结束时的最终补丁(可能与初始不同——经过修订); MR 用它而非初始版本
     * @param reason 未通过原因(报告与台账 note 用; 通过时为 null)
     */
    public record ReviewOutcome(ReviewStatus status, int rounds, List<String> evidence,
                                String patch, String reason) {

        public boolean passed() {
            return status == ReviewStatus.PASSED;
        }

        /** 证据链的单行版(卡片/台账摘要用) */
        public String evidenceBrief() {
            return evidence.stream().limit(8).reduce((a, b) -> a + " ∥ " + b).orElse("(无)");
        }
    }
}
