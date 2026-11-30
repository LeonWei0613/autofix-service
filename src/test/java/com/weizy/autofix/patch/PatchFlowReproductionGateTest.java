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
import com.weizy.autofix.review.ReproductionVerifier.ReproductionResult;
import com.weizy.autofix.review.ReviewPipeline;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 复现先行门在 PatchFlow 的接线: T1 自动交付必须有红→绿证据, 无证据降级不碰远端。
 * 复现验证器被 mock(其内部 mvn 执行另在 ReproductionVerifierTest 钉), 这里钉的是
 * "验证结果如何决定交付与否"这道闸——可信度硬闸的落点。
 */
class PatchFlowReproductionGateTest {

    private static final String DIFF = "--- a/Foo.java\n+++ b/Foo.java\n@@ -1 +1 @@\n-x\n+y\n";
    private static final Path REPO = Path.of("/tmp/repo");
    private static final Pattern PATTERN = new Pattern(
            "java.lang.NullPointerException#com.x.Foo#doWork", "空指针", "NPE",
            "rc", "fix", Pattern.RiskLevel.SEMI, List.of("compile"), false, Path.of("patterns/npe.md"));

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
    private final PatchFormatFixer formatFixer = mock(PatchFormatFixer.class);
    private final ReproductionVerifier reproduction = mock(ReproductionVerifier.class);

    private PatchFlow flow;

    @BeforeEach
    void setUp() {
        props.getPatch().setMode("full");
        when(grading.decide(any(), any())).thenReturn(new GradingDecider.Grade("SEMI", List.of()));
        when(generator.generate(any(), any())).thenReturn(Optional.of(
                new PatchGenerator.GeneratedPatch(DIFF, List.of("Foo.java"), 1)));
        when(worktrees.ensure(anyString(), anyString(), any())).thenReturn(Path.of("/tmp/wt/svc"));
        when(worktrees.newPath(anyString(), anyString(), any())).thenReturn(Path.of("/tmp/wt/svc-merge"));
        when(reportWriter.reportDir(anyBoolean())).thenReturn(Path.of("/tmp/reports"));
        when(applier.apply(any(), anyString())).thenReturn(null);
        when(reviewPipeline.review(any(), anyInt(), anyInt())).thenReturn(new ReviewPipeline.ReviewOutcome(
                ReviewPipeline.ReviewStatus.PASSED, 1, List.of("compile✓"), DIFF, null));
        when(branches.publish(anyString(), anyString(), any(), any(), anyString(), any()))
                .thenReturn(new GitBranchOperator.PublishResult("PUBLISHED", "fix/AF-T", "merge/AF-T", null));
        when(mrPublisher.create(anyString(), anyString(), any(), anyString(), any()))
                .thenReturn(new MrPublisher.MrResult("MR_CREATED", "http://mr/1"));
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

    private PatchFlow.PatchFlowResult run(boolean requireRepro) {
        return flow.run("AF-T", "svc", REPO, DIFF, Optional.of(PATTERN), diagnosis(), true, false, requireRepro);
    }

    @Test
    void verifiedReproductionProceedsToDelivery() {
        when(reproduction.verify(any())).thenReturn(new ReproductionResult(
                true, true, true, false, "src/test/java/FooReproTest.java", "FooReproTest", "红→绿成立", "code"));

        PatchFlow.PatchFlowResult r = run(true);

        assertEquals("MR_CREATED", r.outcome());
        verify(reproduction).verify(any());
        verify(branches).publish(anyString(), anyString(), any(), any(), anyString(), any());
    }

    @Test
    void failedReproductionDemotesAndNeverTouchesRemote() {
        when(reproduction.verify(any())).thenReturn(new ReproductionResult(
                false, false, false, false, null, null, "绿检失败: 补丁未对症", null));

        PatchFlow.PatchFlowResult r = run(true);

        assertEquals("REPRO_FAILED", r.outcome());
        verifyNoInteractions(branches, mrPublisher);
        verify(worktrees).remove(Path.of("/tmp/wt/svc"), REPO);
    }

    @Test
    void infraReproductionDemotesAndNeverTouchesRemote() {
        when(reproduction.verify(any())).thenReturn(new ReproductionResult(
                false, false, false, true, null, null, "mvn 不可用", null));

        PatchFlow.PatchFlowResult r = run(true);

        assertEquals("INFRA_FAILED", r.outcome());
        verifyNoInteractions(branches, mrPublisher);
    }

    @Test
    void notRequiredSkipsReproductionEntirely() {
        PatchFlow.PatchFlowResult r = run(false);

        assertEquals("MR_CREATED", r.outcome());
        verify(reproduction, never()).verify(any());
    }
}