package com.weizy.autofix.review;

import com.weizy.autofix.llm.LlmClient;
import com.weizy.autofix.llm.LlmDiagnosis;
import com.weizy.autofix.patch.PatchApplier;
import com.weizy.autofix.patch.WorktreeContext;
import com.weizy.autofix.patch.WorktreeManager;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.ArrayDeque;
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
import static org.mockito.Mockito.when;

/**
 * 多轮审查状态机终止条件测试(方案决策 4 的行为定义)。
 * 终止条件是这套系统"什么时候敢自动通过"的全部边界, 每一条都要有测试钉死:
 *   连续 2 轮全绿 + high 才过; redline 立即停; 同一失败连续 2 轮空停;
 *   轮数上限兜底; 修订产物重过门禁。
 */
class ReviewPipelineTest {

    private static final String DIFF = "--- a/Foo.java\n+++ b/Foo.java\n@@ -1 +1 @@\n-x\n+y\n";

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
        LlmDiagnosis d = new LlmDiagnosis();
        d.setRootCause("test");
        d.setConfidence(confidence);
        return new WorktreeContext("AF-T", "svc", Path.of("/repo"), Path.of("/wt"), DIFF, d);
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

    @Test
    void passesAfterTwoGreenRoundsWithHighConfidence() {
        ScriptedGate g = new ScriptedGate("all").then(GateResult.pass(), GateResult.pass());
        ReviewPipeline.ReviewOutcome out = pipeline(g).review(ctx("high"), 5);
        assertTrue(out.passed());
        assertEquals(2, out.rounds());
    }

    @Test
    void greenButMediumConfidenceFails() {
        // 方案刻意保守: 全 gate 绿但置信度不到 high, 照样转人工
        ScriptedGate g = new ScriptedGate("all").then(GateResult.pass(), GateResult.pass());
        ReviewPipeline.ReviewOutcome out = pipeline(g).review(ctx("medium"), 5);
        assertFalse(out.passed());
        assertEquals(ReviewPipeline.ReviewStatus.REVIEW_FAILED, out.status());
        assertTrue(out.reason().contains("置信度"));
    }

    @Test
    void firstGreenRoundIsNotEnough() {
        // 首轮绿必须再确认一轮(可能碰巧过), 脚本耗尽后恒绿 → 第二轮也绿才 PASSED
        ScriptedGate g = new ScriptedGate("all").then(GateResult.pass());
        ReviewPipeline.ReviewOutcome out = pipeline(g).review(ctx("high"), 5);
        assertTrue(out.passed());
        assertEquals(2, out.rounds());
    }

    @Test
    void redlineTerminatesImmediately() {
        ScriptedGate g = new ScriptedGate("sec").then(GateResult.redline("命中命令执行模式"));
        ReviewPipeline.ReviewOutcome out = pipeline(g).review(ctx("high"), 5);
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
        ReviewPipeline.ReviewOutcome out = pipeline(g).review(ctx("high"), 5);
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
        ReviewPipeline.ReviewOutcome out = pipeline(g).review(ctx("high"), 5);
        assertEquals(ReviewPipeline.ReviewStatus.REVIEW_FAILED, out.status());
        assertTrue(out.reason().contains("上限"));
    }

    @Test
    void revisionAppliedThenPasses() {
        stubHealthyRevision();
        // 轮 1 失败 → 修订 → 轮 2/3 连续绿 → PASSED(共 3 轮)
        ScriptedGate g = new ScriptedGate("compile").then(
                GateResult.failOne("错误A"), GateResult.pass(), GateResult.pass());
        ReviewPipeline.ReviewOutcome out = pipeline(g).review(ctx("high"), 5);
        assertTrue(out.passed());
        assertEquals(3, out.rounds());
    }

    @Test
    void llmRefusalFailsReview() {
        when(llmClient.revisePatch(any(), anyList())).thenReturn(Optional.empty());
        ScriptedGate g = new ScriptedGate("compile").then(GateResult.failOne("错误A"));
        ReviewPipeline.ReviewOutcome out = pipeline(g).review(ctx("high"), 5);
        assertEquals(ReviewPipeline.ReviewStatus.REVIEW_FAILED, out.status());
        assertTrue(out.reason().contains("无法修订"));
    }

    @Test
    void malformedRevisionOutputRejected() {
        // 修订产物不是合法 diff: 硬凑防线兜底(修订不豁免门禁)
        when(llmClient.revisePatch(any(), anyList())).thenReturn(Optional.of("看起来是代码不是 diff"));
        ScriptedGate g = new ScriptedGate("compile").then(GateResult.failOne("错误A"));
        ReviewPipeline.ReviewOutcome out = pipeline(g).review(ctx("high"), 5);
        assertEquals(ReviewPipeline.ReviewStatus.REVIEW_FAILED, out.status());
        assertTrue(out.reason().contains("不是合法 unified diff"));
    }

    @Test
    void reapplyFailureFailsReview() {
        when(llmClient.revisePatch(any(), anyList())).thenReturn(Optional.of(DIFF));
        when(worktrees.reset(any())).thenReturn(true);
        when(applier.apply(any(), anyString())).thenReturn("patch does not apply");
        ScriptedGate g = new ScriptedGate("compile").then(GateResult.failOne("错误A"));
        ReviewPipeline.ReviewOutcome out = pipeline(g).review(ctx("high"), 5);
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
        ReviewPipeline.ReviewOutcome out = pipeline(bomb).review(ctx("high"), 5);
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
}
