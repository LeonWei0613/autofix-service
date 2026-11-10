package com.weizy.autofix.review;

import com.weizy.autofix.llm.LlmClient;
import com.weizy.autofix.llm.LlmDiagnosis;
import com.weizy.autofix.patch.PatchApplier;
import com.weizy.autofix.patch.WorktreeContext;
import com.weizy.autofix.patch.WorktreeManager;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 多轮审查状态机终止条件测试(方案决策 4 的行为定义)。
 * 终止条件是这套系统"什么时候敢自动通过"的全部边界, 每一条都要有测试钉死:
 *   连续 minGreenRounds 轮全绿(默认 1) + high 才过; redline 立即停;
 *   同一失败连续 2 轮空停; 轮数上限兜底; 修订产物重过门禁。
 *
 * minGreenRounds 默认 1 的理由见 ReviewPipeline 类注释(T3 5.4): 4 个 gate 里只有
 * diff-checklist 是随机判定, compile/unit-test/security-scan 重跑零信息增量,
 * "连续两轮全绿"度量的是裁判方差而非补丁稳定性。这里同时钉死旋钮两端——
 * 配 2 时恢复旧的双轮要求, 配 <1 时按 1 处理(否则 greenStreak>=0 恒真会直接放行)。
 *
 * 第四类终止条件 infra(判据失效)单独一节: 它必须像 redline 一样立即终止, 但理由与
 * 接手人完全不同(redline 找安全负责人, infra 找工具链)。把它当 fail 处理的代价是
 * 白烧一轮 LLM 修订 + 将归因写成"LLM 无法修订"(AF-20261106-425 实测踩过的坑)。
 */
class ReviewPipelineTest {

    private static final String DIFF = "--- a/Foo.java\n+++ b/Foo.java\n@@ -1 +1 @@\n-x\n+y\n";

    /** 生产默认值(patch.min-green-rounds), 大部分用例用它 */
    private static final int DEFAULT_MIN_GREEN = 1;

    private final LlmClient llmClient = mock(LlmClient.class);
    private final WorktreeManager worktrees = mock(WorktreeManager.class);
    private final PatchApplier applier = mock(PatchApplier.class);

    /** 可编程 gate: 按脚本逐轮返回结果, 脚本耗尽后恒绿(只驱动关心的轮次) */
    private static final class ScriptedGate implements Gate {
        private final String n;
        private final Deque<GateResult> script = new ArrayDeque<>();

        private ScriptedGate(String n) {
            this.n = n;
        }

        private ScriptedGate then(GateResult... rs) {
            script.addAll(List.of(rs));
            return this;
        }

        @Override
        public String name() {
            return n;
        }

        @Override
        public GateResult run(WorktreeContext ctx) {
            return script.isEmpty() ? GateResult.pass() : script.poll();
        }
    }

    private WorktreeContext ctx(String confidence) {
        return ctx(confidence, true);
    }

    /**
     * @param lineVerified 代码版本校验位(客观闸)。默认 true: 本文件绝大多数用例考的是
     *                     confidence / minGreenRounds 这些旋钮, 不该被新加的客观闸挡掉;
     *                     专测客观闸的用例显式传 false。
     */
    private WorktreeContext ctx(String confidence, boolean lineVerified) {
        LlmDiagnosis d = new LlmDiagnosis();
        d.setRootCause("test");
        d.setConfidence(confidence);
        return new WorktreeContext("AF-T", "svc", Path.of("/repo"), Path.of("/wt"), DIFF, d, lineVerified);
    }

    private ReviewPipeline pipeline(Gate... gates) {
        return new ReviewPipeline(List.of(gates), llmClient, worktrees, applier);
    }

    /** 修订链路全绿: LLM 出修订 diff + worktree 重置成功 + 重新应用成功 */
    private void stubHealthyRevision() {
        when(llmClient.revisePatch(any(), anyList())).thenReturn(Optional.of(DIFF));
        when(worktrees.reset(any())).thenReturn(true);
        when(applier.apply(any(), anyString())).thenReturn(null);
    }

    // ==================== 通过条件: minGreenRounds 旋钮 ====================

    @Test
    void passesOnFirstGreenRoundWithHighConfidence() {
        // 默认 minGreenRounds=1: 首轮全绿 + high 即通过, 不再空跑第二轮
        // (T3 -637 的 1173s 里 4 次 mvn compile 就是这么烧掉的)
        ScriptedGate g = new ScriptedGate("all").then(GateResult.pass(), GateResult.pass());
        ReviewPipeline.ReviewOutcome out = pipeline(g).review(ctx("high"), 5, DEFAULT_MIN_GREEN);
        assertTrue(out.passed());
        assertEquals(1, out.rounds());
    }

    @Test
    void minGreenRoundsTwoRestoresDoubleGreenRequirement() {
        // 旋钮另一端: 配 2 时恢复 V2.2 原行为(首轮绿不算, 第二轮也绿才过)
        ScriptedGate g = new ScriptedGate("all").then(GateResult.pass(), GateResult.pass());
        ReviewPipeline.ReviewOutcome out = pipeline(g).review(ctx("high"), 5, 2);
        assertTrue(out.passed());
        assertEquals(2, out.rounds());
    }

    @Test
    void minGreenRoundsTwoWithSecondRoundRedDoesNotPass() {
        // 配 2 且第二轮转红: greenStreak 归零, 之后还要**再攒满两轮**绿才出口——
        // 轮1绿(streak=1) → 轮2红(streak=0, 修订) → 轮3绿(streak=1) → 轮4绿(streak=2, 过)。
        // 这正是 T3 -637 第3轮绿第4轮红的形态: 一次转红的代价是多烧两轮 mvn + LLM,
        // 保留旋钮就是为了能复现旧行为并看清它的成本
        stubHealthyRevision();
        ScriptedGate g = new ScriptedGate("all").then(
                GateResult.pass(), GateResult.failOne("第2轮新挑出的毛病"), GateResult.pass());
        ReviewPipeline.ReviewOutcome out = pipeline(g).review(ctx("high"), 5, 2);
        assertTrue(out.passed());
        assertEquals(4, out.rounds());
    }

    @Test
    void minGreenRoundsBelowOneIsClampedToOne() {
        // 配 0 按 1 处理: 否则 greenStreak >= 0 恒真, gate 结果还没看就判通过
        ScriptedGate g = new ScriptedGate("all").then(GateResult.pass());
        ReviewPipeline.ReviewOutcome out = pipeline(g).review(ctx("high"), 5, 0);
        assertTrue(out.passed());
        assertEquals(1, out.rounds());
    }

    @Test
    void negativeMinGreenRoundsIsClampedToOne() {
        ScriptedGate g = new ScriptedGate("all").then(GateResult.pass());
        ReviewPipeline.ReviewOutcome out = pipeline(g).review(ctx("high"), 5, -3);
        assertTrue(out.passed());
        assertEquals(1, out.rounds());
    }

    // ==================== 置信度门槛(与 minGreenRounds 独立) ====================

    @Test
    void greenButMediumConfidenceFails() {
        // 方案刻意保守: 全 gate 绿但置信度不到 high, 照样转人工。
        // 单轮通过下这个判定提前到第 1 轮, 省掉一整轮 mvn + LLM
        ScriptedGate g = new ScriptedGate("all").then(GateResult.pass(), GateResult.pass());
        ReviewPipeline.ReviewOutcome out = pipeline(g).review(ctx("medium"), 5, DEFAULT_MIN_GREEN);
        assertFalse(out.passed());
        assertEquals(ReviewPipeline.ReviewStatus.REVIEW_FAILED, out.status());
        assertTrue(out.reason().contains("置信度"));
        assertEquals(1, out.rounds());
    }

    // ==================== 客观闸: 代码版本校验(lineVerified) ====================

    @Test
    void greenAndHighButLineUnverifiedFails() {
        // 2026-11-09 加这道闸的动因: confidence 是模型自评的(prompt 原文「依据证据充分度
        // 自评」), confidenceLabel() 又只做字符串归一化, 全链路没有任何客观封顶。
        // 当天实测: 同一份证据(陈旧基线 182e3797, 版本校验=false)只把模型从
        // qwen3.8-flash 换成 qwen3.8-2.4t-a95b, 自报置信度就从 medium 变成 high。
        // 全 gate 绿 + high 就 PASSED, 等于"换个模型就能放行一条建立在错位基线上的补丁"。
        ScriptedGate g = new ScriptedGate("all").then(GateResult.pass(), GateResult.pass());
        ReviewPipeline.ReviewOutcome out = pipeline(g).review(ctx("high", false), 5, DEFAULT_MIN_GREEN);
        assertFalse(out.passed());
        assertEquals(ReviewPipeline.ReviewStatus.REVIEW_FAILED, out.status());
        assertTrue(out.reason().contains("版本校验"), "理由必须点名版本校验: " + out.reason());
    }

    @Test
    void lineUnverifiedReasonIsNotConfusedWithConfidenceReason() {
        // 两种 REVIEW_FAILED 的接手动作完全不同: 版本校验没过要人去查基线/堆栈是不是错位
        // (工具链与数据问题), 置信度不足才是要人去改补丁。混成一句就又造一次归因错位
        // ——INFRA_FAILED 那一节的存在理由与此完全相同。
        ScriptedGate g1 = new ScriptedGate("all").then(GateResult.pass());
        String unverified = pipeline(g1).review(ctx("high", false), 5, DEFAULT_MIN_GREEN).reason();
        ScriptedGate g2 = new ScriptedGate("all").then(GateResult.pass());
        String lowConfidence = pipeline(g2).review(ctx("medium", true), 5, DEFAULT_MIN_GREEN).reason();

        assertTrue(unverified.contains("版本校验"));
        assertFalse(unverified.contains("置信度"), "版本校验的理由里不该提置信度: " + unverified);
        assertTrue(lowConfidence.contains("置信度"));
        assertFalse(lowConfidence.contains("版本校验"), "置信度的理由里不该提版本校验: " + lowConfidence);
    }

    @Test
    void lineUnverifiedTerminatesWithoutBurningRevisionLlm() {
        // 与 infra/redline 同一取向: 客观条件不满足时修订救不了(修订补丁不会让行号
        // 重新对齐), 白烧一轮 LLM 还会把归因写成"LLM 无法修订"
        ScriptedGate g = new ScriptedGate("all").then(GateResult.pass(), GateResult.pass());
        ReviewPipeline.ReviewOutcome out = pipeline(g).review(ctx("high", false), 5, DEFAULT_MIN_GREEN);
        assertEquals(1, out.rounds());
        verifyNoInteractions(llmClient);
    }

    @Test
    void lineVerifiedIsNecessaryButNotSufficient() {
        // 反向对照: 客观闸过了但置信度不足, 仍然不放行——两道闸是 AND 不是 OR
        ScriptedGate g = new ScriptedGate("all").then(GateResult.pass());
        ReviewPipeline.ReviewOutcome out = pipeline(g).review(ctx("medium", true), 5, DEFAULT_MIN_GREEN);
        assertFalse(out.passed());
    }

    @Test
    void revisionRoundsCarryLineVerifiedForward() {
        // 修订会重建 WorktreeContext; lineVerified 漏传会静默退化成 false,
        // 于是"修订过一轮的补丁永远无法 PASSED"——这是最难查的一类 bug
        // (不报错、不抛异常, 只是永远不过, 看日志还会以为是补丁真不行)。
        // 用 minGreenRounds=2 强制走一次修订, 再断言最后一轮 gate 看到的还是 true。
        stubHealthyRevision();
        List<WorktreeContext> seen = new ArrayList<>();
        Deque<GateResult> script = new ArrayDeque<>(List.of(
                GateResult.pass(), GateResult.failOne("第2轮新挑出的毛病"),
                GateResult.pass(), GateResult.pass()));
        Gate recording = new Gate() {
            @Override
            public String name() {
                return "recording";
            }

            @Override
            public GateResult run(WorktreeContext c) {
                seen.add(c);
                return script.isEmpty() ? GateResult.pass() : script.poll();
            }
        };

        ReviewPipeline.ReviewOutcome out = pipeline(recording).review(ctx("high"), 5, 2);

        assertTrue(out.passed());
        assertEquals(4, out.rounds());
        assertEquals(4, seen.size(), "应该跑了四轮 gate");
        assertTrue(seen.stream().allMatch(WorktreeContext::lineVerified),
                "修订重建 ctx 后 lineVerified 必须原样带过去");
    }

    // ==================== 其余终止条件(与 minGreenRounds 无关) ====================

    @Test
    void redlineTerminatesImmediately() {
        ScriptedGate g = new ScriptedGate("sec").then(GateResult.redline("命中命令执行模式"));
        ReviewPipeline.ReviewOutcome out = pipeline(g).review(ctx("high"), 5, DEFAULT_MIN_GREEN);
        assertEquals(ReviewPipeline.ReviewStatus.REDLINE, out.status());
        assertEquals(1, out.rounds());
        assertTrue(out.reason().contains("安全红线"));
    }

    @Test
    void flatFailureTerminatesAfterRepeatedSameFinding() {
        stubHealthyRevision();
        // 三轮同一句失败: 轮 2 无新证据(flat=1), 轮 3 flat=2 → 空转终止
        ScriptedGate g = new ScriptedGate("compile").then(
                GateResult.failOne("错误A"), GateResult.failOne("错误A"), GateResult.failOne("错误A"));
        ReviewPipeline.ReviewOutcome out = pipeline(g).review(ctx("high"), 5, DEFAULT_MIN_GREEN);
        assertEquals(ReviewPipeline.ReviewStatus.REVIEW_FAILED, out.status());
        assertTrue(out.reason().contains("空转"));
        assertEquals(3, out.rounds());
    }

    @Test
    void newEvidenceResetsFlatStreak() {
        stubHealthyRevision();
        // 每轮都是新失败: 不触发空停, 由轮数上限终止
        ScriptedGate g = new ScriptedGate("compile").then(
                GateResult.failOne("错误1"), GateResult.failOne("错误2"),
                GateResult.failOne("错误3"), GateResult.failOne("错误4"),
                GateResult.failOne("错误5"));
        ReviewPipeline.ReviewOutcome out = pipeline(g).review(ctx("high"), 5, DEFAULT_MIN_GREEN);
        assertEquals(ReviewPipeline.ReviewStatus.REVIEW_FAILED, out.status());
        assertTrue(out.reason().contains("上限"));
    }

    @Test
    void revisionAppliedThenPasses() {
        stubHealthyRevision();
        // 轮 1 失败 → 修订 → 轮 2 绿即通过(单轮通过下比旧行为省 1 轮)
        ScriptedGate g = new ScriptedGate("compile").then(
                GateResult.failOne("错误A"), GateResult.pass(), GateResult.pass());
        ReviewPipeline.ReviewOutcome out = pipeline(g).review(ctx("high"), 5, DEFAULT_MIN_GREEN);
        assertTrue(out.passed());
        assertEquals(2, out.rounds());
    }

    @Test
    void llmRefusalFailsReview() {
        when(llmClient.revisePatch(any(), anyList())).thenReturn(Optional.empty());
        ScriptedGate g = new ScriptedGate("compile").then(GateResult.failOne("错误A"));
        ReviewPipeline.ReviewOutcome out = pipeline(g).review(ctx("high"), 5, DEFAULT_MIN_GREEN);
        assertEquals(ReviewPipeline.ReviewStatus.REVIEW_FAILED, out.status());
        assertTrue(out.reason().contains("无法修订"));
    }

    @Test
    void malformedRevisionOutputRejected() {
        // 修订产物不是合法 diff: 硬凑防线兜底(修订不豁免门禁)
        when(llmClient.revisePatch(any(), anyList())).thenReturn(Optional.of("看起来是代码不是 diff"));
        ScriptedGate g = new ScriptedGate("compile").then(GateResult.failOne("错误A"));
        ReviewPipeline.ReviewOutcome out = pipeline(g).review(ctx("high"), 5, DEFAULT_MIN_GREEN);
        assertEquals(ReviewPipeline.ReviewStatus.REVIEW_FAILED, out.status());
        assertTrue(out.reason().contains("不是合法 unified diff"));
    }

    @Test
    void reapplyFailureFailsReview() {
        when(llmClient.revisePatch(any(), anyList())).thenReturn(Optional.of(DIFF));
        when(worktrees.reset(any())).thenReturn(true);
        when(applier.apply(any(), anyString())).thenReturn("patch does not apply");
        ScriptedGate g = new ScriptedGate("compile").then(GateResult.failOne("错误A"));
        ReviewPipeline.ReviewOutcome out = pipeline(g).review(ctx("high"), 5, DEFAULT_MIN_GREEN);
        assertEquals(ReviewPipeline.ReviewStatus.REVIEW_FAILED, out.status());
        assertTrue(out.reason().contains("应用失败"));
    }

    @Test
    void gateExceptionTreatedAsFailureNotCrash() {
        // gate 内部异常按该 gate 失败处理: 一个 gate 崩不该炸掉整条链
        Gate bomb = new Gate() {
            @Override
            public String name() {
                return "bomb";
            }

            @Override
            public GateResult run(WorktreeContext c) {
                throw new IllegalStateException("gate 崩了");
            }
        };
        when(llmClient.revisePatch(any(), anyList())).thenReturn(Optional.empty());
        ReviewPipeline.ReviewOutcome out = pipeline(bomb).review(ctx("high"), 5, DEFAULT_MIN_GREEN);
        assertEquals(ReviewPipeline.ReviewStatus.REVIEW_FAILED, out.status());
        assertTrue(out.reason().contains("gate 执行异常") || out.reason().contains("无法修订"));
    }

    @Test
    void verifyOnceRunsSingleRoundOnly() {
        // 人工重验入口: 只跑一轮 gate, 不修订不推进状态机
        ScriptedGate g = new ScriptedGate("compile").then(GateResult.failOne("错误A"), GateResult.pass());
        RoundResult r = pipeline(g).verifyOnce(ctx("high"));
        assertFalse(r.allPassed());
        assertTrue(r.allFindings().contains("[compile] 错误A"));
        assertEquals("compile✗", r.summary());
    }

    // ==================== infra(判据失效): 立即终止且不进修订轮 ====================

    @Test
    void infraTerminatesImmediatelyWithoutAskingLlmToRevise() {
        // 核心回归针: 修订救不了"仓库没有 pom"。一旦进了修订轮, LLM 返回空就会被
        // 记成"LLM 拒绝/无法修订(发现不可自动修复)", 把人引向补丁而不是工具链
        ScriptedGate g = new ScriptedGate("compile")
                .then(GateResult.infra("仓库根目录无 pom.xml"));
        ReviewPipeline.ReviewOutcome out = pipeline(g).review(ctx("high"), 5, DEFAULT_MIN_GREEN);
        assertEquals(ReviewPipeline.ReviewStatus.INFRA_FAILED, out.status());
        assertEquals(1, out.rounds());
        assertTrue(out.reason().contains("环境故障"));
        assertTrue(out.reason().contains("仓库根目录无 pom.xml"), "终止理由必须带上可行动的细节");
        verifyNoInteractions(llmClient);
    }

    @Test
    void infraDoesNotConsumeRoundBudget() {
        // maxRounds=1 也得完整报出 infra: 不能因为轮数预算小而退化成"轮数达上限"
        ScriptedGate g = new ScriptedGate("compile").then(GateResult.infra("mvn 不可用"));
        ReviewPipeline.ReviewOutcome out = pipeline(g).review(ctx("high"), 1, DEFAULT_MIN_GREEN);
        assertEquals(ReviewPipeline.ReviewStatus.INFRA_FAILED, out.status());
        assertTrue(out.reason().contains("mvn 不可用"));
    }

    @Test
    void redlineTakesPrecedenceOverInfraInSameRound() {
        // 同一轮两者共存时先报红线: 安全结论比工具链结论更该先被人看到。
        // gate 链顺序故意把 infra 放前, 证明优先级靠的是判定而不是链序
        ScriptedGate infra = new ScriptedGate("compile").then(GateResult.infra("no POM"));
        ScriptedGate sec = new ScriptedGate("security-scan").then(GateResult.redline("命中命令执行模式"));
        ReviewPipeline.ReviewOutcome out = pipeline(infra, sec).review(ctx("high"), 5, DEFAULT_MIN_GREEN);
        assertEquals(ReviewPipeline.ReviewStatus.REDLINE, out.status());
        assertTrue(out.reason().contains("安全红线"));
    }

    @Test
    void infraReasonPicksInfraFindingNotOtherGateFailure() {
        // 同轮里另一个 gate 真的编译失败了: 终止理由必须取 infra 那条。
        // 取 allFindings().get(0) 会把理由写成真实编译错误, 归因又错一次
        ScriptedGate compile = new ScriptedGate("compile").then(GateResult.failOne("找不到符号 log"));
        ScriptedGate test = new ScriptedGate("unit-test").then(GateResult.infra("there is no POM in this directory"));
        ReviewPipeline.ReviewOutcome out = pipeline(compile, test).review(ctx("high"), 5, DEFAULT_MIN_GREEN);
        assertEquals(ReviewPipeline.ReviewStatus.INFRA_FAILED, out.status());
        assertTrue(out.reason().contains("there is no POM"));
        assertFalse(out.reason().contains("找不到符号"), "不得拿别的 gate 的失败充当环境故障理由");
    }

    @Test
    void summaryMarksInfraWithDistinctSymbol() {
        // ⚙ 必须与 ✗ 区分开: 报告里两者长得一样的话, 人还是会去查补丁
        ScriptedGate g = new ScriptedGate("compile").then(GateResult.infra("no POM"));
        RoundResult r = pipeline(g).verifyOnce(ctx("high"));
        assertTrue(r.anyInfra());
        assertFalse(r.anyRedline());
        assertFalse(r.allPassed());
        assertEquals("compile⚙", r.summary());
        assertEquals("no POM", r.firstInfraFinding());
    }

    @Test
    void symbolPrecedenceKeepsRedlineStrongest() {
        // 符号优先级: 红线 > 环境故障 > 通过/失败(一个 gate 只能有一个语义最强的标记)
        assertEquals("⛔", RoundResult.symbol(GateResult.redline("x")));
        assertEquals("⚙", RoundResult.symbol(GateResult.infra("x")));
        assertEquals("✓", RoundResult.symbol(GateResult.pass()));
        assertEquals("✓", RoundResult.symbol(GateResult.passWithNote("无对应测试类")));
        assertEquals("✗", RoundResult.symbol(GateResult.failOne("x")));
    }
}
