package com.weizy.autofix.patch;

import com.weizy.autofix.card.DeliveryNotifier;
import com.weizy.autofix.config.AutoFixProperties;
import com.weizy.autofix.gitops.GitBranchOperator;
import com.weizy.autofix.gitops.MrPublisher;
import com.weizy.autofix.ledger.FixRecordStore;
import com.weizy.autofix.ledger.Pattern;
import com.weizy.autofix.ledger.PatternCaseStore;
import com.weizy.autofix.llm.LlmDiagnosis;
import com.weizy.autofix.pipeline.GradingDecider;
import com.weizy.autofix.report.ReportWriter;
import com.weizy.autofix.review.ReproductionVerifier;
import com.weizy.autofix.review.ReviewPipeline;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 强制 dry-run 的边界测试(T3 回放的"断言不碰远端"交付项)。
 *
 * 全部用例都把 patch.mode 配成 **full**: 回放靠的是 pipelineDryRun 参数而不是配置,
 * 只有在最危险的配置下验证, 才能证明"即便有人把生产切到 full, 回放依然不会推分支提 MR"。
 */
class PatchFlowDryRunBoundaryTest {

    private static final String DIFF = "--- a/Foo.java\n+++ b/Foo.java\n@@ -1 +1 @@\n-x\n+y\n";
    private static final Path REPO = Path.of("/tmp/repo");
    private static final Pattern PATTERN = new Pattern(
            "java.lang.NullPointerException#com.xiaoluyy.demo.FooServiceImpl#doWork",
            "空指针未判空", "NPE", "历史根因", "历史修复", Pattern.RiskLevel.SEMI,
            List.of("compile"), false, Path.of("patterns/npe.md"));

    private final AutoFixProperties props = new AutoFixProperties();
    private final GradingDecider grading = mock(GradingDecider.class);
    private final PatchGenerator generator = mock(PatchGenerator.class);
    private final PatchApplier applier = mock(PatchApplier.class);
    private final WorktreeManager worktrees = mock(WorktreeManager.class);
    private final ReviewPipeline reviewPipeline = mock(ReviewPipeline.class);
    private final GitBranchOperator branches = mock(GitBranchOperator.class);
    private final MrPublisher mrPublisher = mock(MrPublisher.class);
    private final FixRecordStore ledger = mock(FixRecordStore.class);
    private final PatternCaseStore cases = mock(PatternCaseStore.class);
    private final ReportWriter reportWriter = mock(ReportWriter.class);
    private final DeliveryNotifier notifier = mock(DeliveryNotifier.class);
    // 不 stub: 默认的 empty/null 等价于"没重试过", 不影响本类钉的 dry-run 边界
    private final PatchFormatFixer formatFixer = mock(PatchFormatFixer.class);
    private final ReproductionVerifier reproduction = mock(ReproductionVerifier.class);

    private PatchFlow flow;

    @BeforeEach
    void setUp() {
        props.getPatch().setMode("full");
        props.getPatch().setMaxReviewRounds(5);
        when(grading.decide(any(), any())).thenReturn(new GradingDecider.Grade("SEMI", List.of()));
        when(generator.generate(any(), any())).thenReturn(Optional.of(
                new PatchGenerator.GeneratedPatch(DIFF, List.of("Foo.java"), 1)));
        when(worktrees.ensure(anyString(), anyString(), any())).thenReturn(Path.of("/tmp/autofix-wt/svc"));
        // full 路径会取 merge worktree 路径并 toString(), 不 stub 就是 NPE 而不是真实失败
        when(worktrees.newPath(anyString(), anyString(), any())).thenReturn(Path.of("/tmp/autofix-wt/svc-merge"));
        // 同理: ⑥ 里的交付通知要拼报告绝对路径, reportDir 不 stub 就返回 null → NPE
        when(reportWriter.reportDir(anyBoolean())).thenReturn(Path.of("/tmp/reports"));
        when(applier.apply(any(), anyString())).thenReturn(null);
        when(reviewPipeline.review(any(), anyInt(), anyInt())).thenReturn(new ReviewPipeline.ReviewOutcome(
                ReviewPipeline.ReviewStatus.PASSED, 2, List.of("compile✓"), DIFF, null));
        flow = new PatchFlow(props, grading, generator, applier, worktrees, reviewPipeline,
                branches, mrPublisher, ledger, cases, reportWriter, notifier, formatFixer, reproduction);
    }

    private LlmDiagnosis diagnosis() {
        LlmDiagnosis d = new LlmDiagnosis();
        d.setRootCause("未判空");
        d.setConfidence("high");
        d.setPatch(DIFF);
        return d;
    }

    @Test
    void pipelineDryRunStopsBeforeRemoteEvenInFullMode() {
        PatchFlow.PatchFlowResult r = flow.run("AF-T", "svc", REPO, DIFF,
                Optional.of(PATTERN), diagnosis(), true, true);

        assertEquals("PATCHED", r.outcome());
        assertNull(r.branchName(), "dry-run 不得有分支名");
        assertNull(r.mrUrl(), "dry-run 不得有 MR");
        // "未建分支未提 MR" 这句披露在 radius 里(PatchFlow 的 dry-run 分支把它拼在半径摘要后面)
        assertTrue(r.radius().contains("未建分支未提 MR"));
        // 远端与成熟度统计一个都不能碰: 分支/MR 是不可逆动作, pattern_case 会灌水成熟度
        verifyNoInteractions(branches, mrPublisher, cases, ledger);
        // dry-run 必须清理 worktree(full 成功路径才保留)。
        // 断言的是 **ensure 返回的那个 Path**而不是 service 名: 按名反推路径去删
        // 正是 2026-11-09 并发误删的手段, 这里把新语义钉住
        verify(worktrees).remove(Path.of("/tmp/autofix-wt/svc"), REPO);
    }

    @Test
    void pipelineDryRunSkipsCaseRecordOnReviewFailure() {
        when(reviewPipeline.review(any(), anyInt(), anyInt())).thenReturn(new ReviewPipeline.ReviewOutcome(
                ReviewPipeline.ReviewStatus.REVIEW_FAILED, 3, List.of("compile✗"), DIFF, "编译失败"));

        PatchFlow.PatchFlowResult r = flow.run("AF-T", "svc", REPO, DIFF,
                Optional.of(PATTERN), diagnosis(), true, true);

        assertEquals("REVIEW_FAILED", r.outcome());
        verifyNoInteractions(branches, mrPublisher, cases, ledger);
    }

    @Test
    void reviewRoundsConfigIsActuallyPassedThrough() {
        // max-review-rounds / min-green-rounds 是 T3 5.4 的旋钮, 配了没传就等于没配。
        // 本文件其余用例都把 reviewPipeline 桩成 anyInt(), 检不出这类断线, 单独钉一条
        props.getPatch().setMaxReviewRounds(4);
        props.getPatch().setMinGreenRounds(2);

        flow.run("AF-T", "svc", REPO, DIFF, Optional.of(PATTERN), diagnosis(), true, true);

        verify(reviewPipeline).review(any(), eq(4), eq(2));
    }

    @Test
    void fullModeWithoutDryRunFlagDoesReachRemote() {
        // 反向对照: 同一条链把 pipelineDryRun 换成 false 就会推分支提 MR、记案例
        // —— 证明上一条用例挡住远端的确实是这个参数, 而不是别处偷偷降级了
        when(branches.publish(anyString(), anyString(), any(), any(), anyString(), any()))
                .thenReturn(new GitBranchOperator.PublishResult("PUBLISHED", "fix/AF-T", "merge/AF-T", null));
        when(mrPublisher.create(anyString(), anyString(), any(), anyString(), any()))
                .thenReturn(new MrPublisher.MrResult("MR_CREATED", "http://mr/1"));

        PatchFlow.PatchFlowResult r = flow.run("AF-T", "svc", REPO, DIFF,
                Optional.of(PATTERN), diagnosis(), true, false);

        assertEquals("MR_CREATED", r.outcome());
        assertEquals("merge/AF-T", r.branchName());
        verify(branches).publish(eq("AF-T"), eq("svc"), eq(REPO), any(), anyString(), any());
        verify(mrPublisher).create(eq("AF-T"), eq("svc"), eq(REPO), eq("merge/AF-T"), any());
        verify(cases).insert(eq(PATTERN.key()), eq("AF-T"), anyString(), eq("STABLE"));
        // 走到 ⑥ 并真的拿到 MR 就必须发交付通知: 不发就等于让 MR 静默烂掉
        // (没人知道要合, 也没人知道合完要调 /merged 回填台账)
        verify(notifier).notify(any());
    }

    @Test
    void shouldReplaySkipsGrayWhitelistButHonorsKillSwitch() {
        props.getPatch().setIncludeServices(List.of("cloudonlineapi"));
        // svc 不在灰度白名单: 生产链路不投补丁, 回放通道照常可跑(回放是验证不是交付)
        assertFalse(flow.shouldAttempt("svc", true, true));
        assertTrue(flow.shouldReplay(true, true));
        // 资格判定不放宽: 无诊断/无补丁资格一律不跑
        assertFalse(flow.shouldReplay(false, false));
        assertFalse(flow.shouldReplay(true, false));
        // off 是总开关, 回放也一票否决
        props.getPatch().setMode("off");
        assertFalse(flow.shouldReplay(true, true));
    }

    @Test
    void abortPathNeverTouchesRemoteEither() {
        when(generator.generate(any(), any())).thenReturn(Optional.empty());
        when(generator.lastAbortReason()).thenReturn("patch 文本不含 unified diff 标记");

        PatchFlow.PatchFlowResult r = flow.run("AF-T", "svc", REPO, DIFF,
                Optional.of(PATTERN), diagnosis(), true, true);

        assertEquals("ABORTED", r.outcome());
        verifyNoInteractions(branches, mrPublisher, cases, ledger);
        verify(worktrees, never()).ensure(anyString(), anyString(), any());
    }
}
