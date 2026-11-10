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
 * 通过条件(AND): 连续 minGreenRounds 轮全绿(默认 1) + 全 gate 绿
 *               + 诊断 confidence = high + **代码版本校验通过**(ctx.lineVerified)。
 * confidence 不到 high 即使全绿也 REVIEW_FAILED——这是方案刻意的保守取向:
 * 半自动的价值在"省人工改码", 不在"强行出 MR"; 模型自己都没把握的修复转人工。
 *
 * 为什么 confidence 之外还要 lineVerified(2026-11-09 加): confidence 是模型**自评**的
 * (DiagnosisPromptBuilder 的 prompt 原文「依据证据充分度自评」), 而 confidenceLabel()
 * 只做字符串归一化, 全链路没有任何客观封顶。当天 AF-20261106-425 实测出三组反常组合:
 * 陈旧基线(182e3797, 版本校验=false)+旧模型=medium; 同一份证据换新模型=high;
 * 修好 remote 让基线变最新(35a80c36, 版本校验=true)+四 gate 全绿, 反而又回 medium。
 * 也就是**证据严格变好、自报置信度变差**, 而只换模型就能在证据一字未变时翻转 PASSED。
 * lineVerified 由 CodeContextProvider 对前 3 个业务帧逐帧核对行号算出, 不受模型影响,
 * 用它给 PASSED 加一道客观闸: 堆栈行号都对不上的诊断, 模型再自信也不放行。
 *
 * minGreenRounds 为何默认 1 而不是 2(T3 5.4 的修正): 4 个 gate 里 compile/unit-test/
 * security-scan 都是确定性判定, 同一补丁重跑结果必然相同——"再跑一轮"对它们零信息增量;
 * 唯一随机的 diff-checklist 重跑只是再掷一次骰子, 而 LLM 每轮都能生成新 nitpick,
 * greenStreak 随时归零。T3 实测 -637 第 3 轮全绿、第 4 轮又红, 4 轮烧 1173s 仍失败。
 * "连续两轮全绿"度量的其实是裁判的方差, 不是补丁的稳定性。兜底改由四处承担:
 * confidence=high、lineVerified(客观, 见上)、full 模式 MR 由人工点合并、
 * pattern_case 积累成熟度。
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
     * @param maxRounds      轮数上限(调用方从配置取; /admin review 可覆盖)
     * @param minGreenRounds 通过所需的最少连续全绿轮数(调用方从配置取); <1 按 1 处理
     * @return status: PASSED / REVIEW_FAILED / REDLINE(安全红线) / INFRA_FAILED(审查环境故障)
     *                 后三者都转人工, 但理由与接手人不同: REVIEW_FAILED 要人改补丁,
     *                 REDLINE 要人判定该不该修, INFRA_FAILED 要人修工具链(补丁本身未被否定)
     */
    public ReviewOutcome review(WorktreeContext ctx, int maxRounds, int minGreenRounds) {
        int minGreen = Math.max(1, minGreenRounds);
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
            // 判据失效不进修订轮: 修订救不了"仓库没有 pom", 白烧一轮 LLM 还会把归因写成
            // "LLM 拒绝/无法修订", 把人引向补丁(实测 AF-20261106-425 就是这么被误判的)。
            // 放在 anyRedline 之后: 同一轮两者共存时优先报红线——安全结论比工具链结论更该先被人看到
            if (r.anyInfra()) {
                log.error("[{}] 第 {} 轮审查判据失效(环境故障, 非补丁问题), 终止转人工: {}",
                        ctx.afNo(), round, r.firstInfraFinding());
                return outcome(ctx, ReviewStatus.INFRA_FAILED, round, evidenceLog, currentPatch,
                        "审查环境故障(补丁质量未得到判定): " + r.firstInfraFinding());
            }
            if (r.allPassed()) {
                greenStreak++;
                // 连续 minGreen 轮全绿 + 两道达标(主观 confidence + 客观 lineVerified) = 通过
                // (minGreen 默认 1, 理由见类注释)
                if (greenStreak >= minGreen) {
                    if (!ctx.lineVerified()) {
                        // 与"置信度不足"分开写: 两者转人工后的接手动作完全不同——
                        // 版本校验没过要人去查基线/堆栈是不是错位(工具链与数据问题),
                        // 置信度不足才是要人去改补丁。混成一句就又造一次归因错位。
                        return outcome(ctx, ReviewStatus.REVIEW_FAILED, round, evidenceLog, currentPatch,
                                "全 gate 绿但代码版本校验未通过(堆栈行号未在选定引用的方法体内落定), "
                                        + "诊断可能建立在错位的基线上, 按保守规则转人工");
                    }
                    if ("high".equals(ctx.diagnosis().confidenceLabel())) {
                        return outcome(ctx, ReviewStatus.PASSED, round, evidenceLog, currentPatch, null);
                    }
                    return outcome(ctx, ReviewStatus.REVIEW_FAILED, round, evidenceLog, currentPatch,
                            "全 gate 绿但诊断置信度为 " + ctx.diagnosis().confidenceLabel() + "(需 high), 按保守规则转人工");
                }
                // 未达 minGreen: 再跑一轮。注意这一轮会**重新调用 LLM 审查**
                // (diff-checklist 不是机器判定), 所以 minGreen>1 是有 token 成本的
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
            // 只换 patchText, lineVerified 必须原样带过去: 它是本次诊断对代码版本的客观结论,
            // 修订补丁不会让行号重新对齐; 漏传会退化成 false, 把 PASSED 永久堵死(静默失效)
            ctx = new WorktreeContext(ctx.afNo(), ctx.service(), ctx.repoPath(), ctx.worktree(),
                    currentPatch, ctx.diagnosis(), ctx.lineVerified());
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

    public enum ReviewStatus {PASSED, REVIEW_FAILED, REDLINE, INFRA_FAILED}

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
