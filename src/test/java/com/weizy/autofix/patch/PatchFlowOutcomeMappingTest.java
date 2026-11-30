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
import org.mockito.ArgumentCaptor;

import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 审查结果 -> 流水线 outcome 的映射测试(非 dry-run 路径, 与 PatchFlowDryRunBoundaryTest 互补)。
 *
 * 钉两件 2026-11-06 修掉的事:
 * ① 原先映射是一个**两分支都返回 "REVIEW_FAILED" 的死三元**, 审查阶段的 REDLINE 被吞成
 *   REVIEW_FAILED——与分级阶段(① 步)返回的 "REDLINE" 不一致, 同一语义两个 outcome,
 *   日报统计与台账按 outcome 检索都会漏。
 * ② INFRA_FAILED 不得记 pattern_case 的 REJECTED: 那张表统计的是"这类补丁被门禁拒了"
 *   的成熟度信号(V2.3 AUTO 档门槛 = 每模式 ≥5 个 pattern_case 且回滚率 <20% 直接用它),
 *   而环境故障时补丁从未被判定过, 记进去等于让工具链的锅永久拉低该 pattern 的可信度。
 *
 * 这里刻意用 pipelineDryRun=false: dry-run 下 recordCase 会提前返回, 断言"没记案例"
 * 会平凡通过, 检不出真实回归。
 */
class PatchFlowOutcomeMappingTest {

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
    // 不 stub: Mockito 对 Optional 返回类型默认给 empty、对 String 给 null,
    // 恰好等价于"没重试过", 于是本类原有的 ABORTED 断言逐字保持成立
    private final PatchFormatFixer formatFixer = mock(PatchFormatFixer.class);
    private final ReproductionVerifier reproduction = mock(ReproductionVerifier.class);

    private PatchFlow flow;

    @BeforeEach
    void setUp() {
        // dry-run: 本文件只关心审查未过时的 outcome 与案例记录, 不该牵扯远端分支
        props.getPatch().setMode("dry-run");
        props.getPatch().setMaxReviewRounds(5);
        when(grading.decide(any(), any())).thenReturn(new GradingDecider.Grade("SEMI", List.of()));
        when(generator.generate(any(), any())).thenReturn(Optional.of(
                new PatchGenerator.GeneratedPatch(DIFF, List.of("Foo.java"), 1)));
        when(worktrees.ensure(anyString(), anyString(), any())).thenReturn(Path.of("/tmp/autofix-wt/svc"));
        when(applier.apply(any(), anyString())).thenReturn(null);
        flow = new PatchFlow(props, grading, generator, applier, worktrees, reviewPipeline,
                branches, mrPublisher, ledger, cases, reportWriter, notifier, formatFixer, reproduction);
    }

    private void stubReview(ReviewPipeline.ReviewStatus status, String reason) {
        when(reviewPipeline.review(any(), anyInt(), anyInt())).thenReturn(
                new ReviewPipeline.ReviewOutcome(status, 1, List.of("compile⚙"), DIFF, reason));
    }

    private LlmDiagnosis diagnosis() {
        LlmDiagnosis d = new LlmDiagnosis();
        d.setRootCause("未判空");
        d.setConfidence("high");
        d.setPatch(DIFF);
        return d;
    }

    private PatchFlow.PatchFlowResult run() {
        // lineVerified 传 true: 本文件考的是"审查未过时 outcome 怎么映射", 审查结果已被桩定,
        // 客观闸的判定另在 ReviewPipelineTest 里钉
        return flow.run("AF-T", "svc", REPO, DIFF, Optional.of(PATTERN), diagnosis(), true, false);
    }

    // ==================== ⓪ corrupt patch 的格式重试接线 ====================

    /**
     * 生成预校验失败且原因是 corrupt patch 时, 必须先问一次 PatchFormatFixer;
     * 救回来就继续走 ③④(而不是直接返回), 救不回才是 ABORTED。
     */
    @Test
    void corruptPatchGetsOneFormatRetryAndContinuesWhenRescued() {
        when(generator.generate(any(), any())).thenReturn(Optional.empty());
        when(generator.lastAbortReason())
                .thenReturn("git apply --check 预校验失败: error: corrupt patch at line 13");
        when(formatFixer.tryFix(any(), any(), anyString())).thenReturn(Optional.of(
                new PatchGenerator.GeneratedPatch(DIFF, List.of("Foo.java"), 1)));
        when(formatFixer.lastAttemptNote()).thenReturn("格式修复第 1 次成功(git apply --check 已通过)");
        stubReview(ReviewPipeline.ReviewStatus.PASSED, null);

        PatchFlow.PatchFlowResult r = run();

        verify(formatFixer).tryFix(any(), any(), anyString());
        assertEquals("PATCHED", r.outcome(), "救回来后必须继续走完审查, 而不是停在生成阶段");
        verify(reviewPipeline).review(any(), anyInt(), anyInt());
    }

    /**
     * 原始报错必须在调 tryFix **之前**存下来: generator.lastAbortReason() 是共享可变字段,
     * tryFix 内部重跑 generate 会把它覆盖成"重试后的报错"。直接读就会丢掉原始病因,
     * 而原始病因是判断"该不该继续治模型的格式能力"的唯一依据。
     */
    @Test
    void abortNotePreservesOriginalReasonAndMentionsTheRetry() {
        when(generator.generate(any(), any())).thenReturn(Optional.empty());
        when(generator.lastAbortReason()).thenReturn("原始 corrupt 报错");
        when(formatFixer.tryFix(any(), any(), anyString())).thenReturn(Optional.empty());
        when(formatFixer.lastAttemptNote()).thenReturn("格式修复第 1 次仍未通过: 仍是 corrupt");

        PatchFlow.PatchFlowResult r = run();

        assertEquals("ABORTED", r.outcome());
        assertTrue(r.note().contains("原始 corrupt 报错"), "note 要带上调用 tryFix 之前存下的原因");
        assertTrue(r.note().contains("格式修复"), "要说出重试过且没救回, 否则人以为根本没试");
        verify(reviewPipeline, never()).review(any(), anyInt(), anyInt());
    }

    // ==================== ① 死三元修复: 三种未过状态各有各的 outcome ====================

    @Test
    void reviewRedlineMapsToRedlineNotReviewFailed() {
        stubReview(ReviewPipeline.ReviewStatus.REDLINE, "安全红线: 命中命令执行模式");

        PatchFlow.PatchFlowResult r = run();

        assertEquals("REDLINE", r.outcome(), "审查阶段的红线曾被死三元吞成 REVIEW_FAILED");
        assertTrue(r.note().contains("安全红线"));
    }

    @Test
    void reviewFailedKeepsItsOwnOutcome() {
        stubReview(ReviewPipeline.ReviewStatus.REVIEW_FAILED, "编译失败");

        assertEquals("REVIEW_FAILED", run().outcome());
    }

    @Test
    void infraFailedHasItsOwnOutcome() {
        stubReview(ReviewPipeline.ReviewStatus.INFRA_FAILED,
                "审查环境故障(补丁质量未得到判定): 仓库根目录无 pom.xml");

        PatchFlow.PatchFlowResult r = run();

        assertEquals("INFRA_FAILED", r.outcome());
        // 理由必须原样透出: 这是人工唯一能看到的"该修工具链"的信号
        assertTrue(r.note().contains("仓库根目录无 pom.xml"), "实际: " + r.note());
    }

    // ==================== ② infra 不污染 pattern_case ====================

    @Test
    void infraFailureDoesNotRecordRejectedCase() {
        stubReview(ReviewPipeline.ReviewStatus.INFRA_FAILED, "审查环境故障: no POM");

        run();

        verify(cases, never()).insert(anyString(), anyString(), anyString(), anyString());
    }

    @Test
    void reviewFailureStillRecordsRejectedCase() {
        // 对照组: 证明上一条不是平凡通过(dry-run 或 mock 没接上都会让 never() 白过)
        stubReview(ReviewPipeline.ReviewStatus.REVIEW_FAILED, "编译失败");

        run();

        verify(cases).insert(eq(PATTERN.key()), eq("AF-T"), anyString(), eq("REJECTED"));
    }

    @Test
    void redlineFromReviewStillRecordsRejectedCase() {
        // 红线是真实的"补丁不该存在"结论, 属于成熟度信号, 与 infra 的语义差别正在于此
        stubReview(ReviewPipeline.ReviewStatus.REDLINE, "安全红线");

        run();

        verify(cases).insert(eq(PATTERN.key()), eq("AF-T"), anyString(), eq("REJECTED"));
    }

    // ==================== 未过一律不碰远端 ====================

    @Test
    void noUnpassedReviewEverTouchesRemote() {
        List<ReviewPipeline.ReviewStatus> unpassed = List.of(
                ReviewPipeline.ReviewStatus.REVIEW_FAILED,
                ReviewPipeline.ReviewStatus.REDLINE,
                ReviewPipeline.ReviewStatus.INFRA_FAILED);
        for (ReviewPipeline.ReviewStatus s : unpassed) {
            stubReview(s, "理由");

            PatchFlow.PatchFlowResult r = run();

            assertNull(r.branchName(), s + " 不得有分支名");
            assertNull(r.mrUrl(), s + " 不得有 MR");
        }
        verifyNoInteractions(branches, mrPublisher);
        // worktree 必须清理: 审查没过就没有保留现场的价值, 留着只会占盘
        // (已不再会"干扰下一次 ensure": 路径带 runId 后每次都是新目录)。
        // 断言的是 ensure 返回的那个 Path 而不是 service 名。
        // 计数放在循环外: 三次 run 共应清理三次, 在循环里用默认 times(1) 第二轮就会假失败
        verify(worktrees, times(unpassed.size())).remove(Path.of("/tmp/autofix-wt/svc"), REPO);
    }

    // ==================== MR/commit 标题回退(2026-11-10 首次真实交付暴露) ====================
    // 背景: title 原本只从 pattern 取, 而首次真实交付的 AF-20261109-335 是"模式命中: 无",
    // 于是 MR 标题退化成 "fix: AF-20261109-335 (AF-20261109-335)"、commit 退化成
    // "fix: 自动修复 (AF-20261109-335)"。半自动闭环里人是最后一道闸,
    // 标题读不出改了什么 = 评审必须去翻报告, 这道闸的成本被白白抬高。

    @Test
    void titlePrefersDiagnosisSummary() {
        LlmDiagnosis d = new LlmDiagnosis();
        d.setSummary("病历PDF打印年龄空值致解析失败");
        d.setRootCause("更长的根因描述, 有 summary 时不该用到它");
        // summary 在 prompt 里被定义为"一句话结论(30 字内)", 天生适合当标题
        assertEquals("病历PDF打印年龄空值致解析失败", PatchFlow.diagnosisTitle(d));
    }

    @Test
    void titleFallsBackToFirstSentenceOfRootCause() {
        LlmDiagnosis d = new LlmDiagnosis();
        d.setRootCause("printPDFSheet 直接 parseInt 导致 NumberFormatException。后半句不该进标题");
        assertEquals("printPDFSheet 直接 parseInt 导致 NumberFormatException",
                PatchFlow.diagnosisTitle(d));
    }

    @Test
    void titleTruncatesOverlongTextWithEllipsis() {
        LlmDiagnosis d = new LlmDiagnosis();
        d.setRootCause("长".repeat(80));
        String t = PatchFlow.diagnosisTitle(d);
        assertEquals(61, t.length(), "60 字符正文 + 1 个省略号");
        assertTrue(t.endsWith("…"),
                "必须让人一眼看出标题被截过; GitBranchOperator 的硬截会把词切一半且不标记");
    }

    @Test
    void titleCollapsesNewlinesSoCommitSubjectStaysOneLine() {
        // git 只取首行作 subject: 根因带换行时不压平, commit 标题就只剩半句
        LlmDiagnosis d = new LlmDiagnosis();
        d.setRootCause("第一行\n第二行\t制表位");
        assertEquals("第一行 第二行 制表位", PatchFlow.diagnosisTitle(d));
    }

    @Test
    void titleIsNullWhenDiagnosisHasNeitherField() {
        assertNull(PatchFlow.diagnosisTitle(new LlmDiagnosis()));
        assertNull(PatchFlow.diagnosisTitle(null));
        // null 是合法返回值: GitBranchOperator 退回 "自动修复", MrPublisher 退回 "fix: {afNo}"
    }

    // ==================== ⑥ 交付通知: 只有真在远端留下东西才推 ====================
    // 这一组是 2026-11-10 补的: 此前本文件**没有任何用例走到 ⑥**,
    // 于是"交付完成后到底通知不通知人"这件事完全没被测试盖住。

    @Test
    void mrCreatedNotifiesDeliveryWithRemoteArtifacts() {
        props.getPatch().setMode("full");
        stubReview(ReviewPipeline.ReviewStatus.PASSED, null);
        when(worktrees.newPath(anyString(), anyString(), any()))
                .thenReturn(Path.of("/tmp/autofix-wt/svc-merge-AF-T-1"));
        when(branches.publish(anyString(), anyString(), any(), any(), anyString(), any()))
                .thenReturn(new GitBranchOperator.PublishResult(
                        "PUBLISHED", "fix/AF-T", "merge/AF-T", null));
        when(mrPublisher.create(anyString(), anyString(), any(), anyString(), any()))
                .thenReturn(new MrPublisher.MrResult("MR_CREATED", "https://codeup.example/change/310"));
        when(reportWriter.reportDir(false)).thenReturn(Path.of("/tmp/reports"));

        PatchFlow.PatchFlowResult r = run();

        assertEquals("MR_CREATED", r.outcome());
        ArgumentCaptor<DeliveryNotifier.Delivery> cap =
                ArgumentCaptor.forClass(DeliveryNotifier.Delivery.class);
        verify(notifier).notify(cap.capture());
        DeliveryNotifier.Delivery d = cap.getValue();
        assertTrue(d.notifiable(), "MR_CREATED 必须被当成可通知的交付");
        assertEquals("AF-T", d.afNo());
        assertEquals("svc", d.service());
        // 分支名优先取 merge 分支: 人工要合的就是它, 报 fix 分支会让人合错基准
        assertEquals("merge/AF-T", d.branchName());
        assertEquals("https://codeup.example/change/310", d.mrUrl());
        // 标题走 pattern 优先(PATTERN.title = "空指针未判空"), 而不是退化成 afNo
        assertEquals("空指针未判空", d.title());
        assertEquals("/tmp/reports/AF-T.md", d.reportPath());
    }

    @Test
    void mrFallbackAlsoNotifiesBecauseBranchNeedsHumanAction() {
        props.getPatch().setMode("full");
        stubReview(ReviewPipeline.ReviewStatus.PASSED, null);
        when(worktrees.newPath(anyString(), anyString(), any()))
                .thenReturn(Path.of("/tmp/autofix-wt/svc-merge-AF-T-1"));
        when(branches.publish(anyString(), anyString(), any(), any(), anyString(), any()))
                .thenReturn(new GitBranchOperator.PublishResult(
                        "PUBLISHED", "fix/AF-T", "merge/AF-T", null));
        // 降级: 分支已推但 MR 未建成(无凭证/服务未映射 project-ids)
        when(mrPublisher.create(anyString(), anyString(), any(), anyString(), any()))
                .thenReturn(new MrPublisher.MrResult("MR_FALLBACK", "https://codeup.example/repo"));
        when(reportWriter.reportDir(false)).thenReturn(Path.of("/tmp/reports"));

        PatchFlow.PatchFlowResult r = run();

        assertEquals("MR_FALLBACK", r.outcome());
        ArgumentCaptor<DeliveryNotifier.Delivery> cap =
                ArgumentCaptor.forClass(DeliveryNotifier.Delivery.class);
        verify(notifier).notify(cap.capture());
        assertTrue(cap.getValue().notifiable(),
                "降级也必须通知: 分支已推到远端, 需要人去手工建 MR, 不推就无人知道");
    }

    @Test
    void dryRunStopsBeforeAnyRemoteOrNotification() {
        // setUp 默认 mode=dry-run: ⑤ 就返回, 绝不能走到分支/MR/通知
        stubReview(ReviewPipeline.ReviewStatus.PASSED, null);

        PatchFlow.PatchFlowResult r = run();

        assertEquals("PATCHED", r.outcome());
        verifyNoInteractions(notifier, branches, mrPublisher);
    }
}
