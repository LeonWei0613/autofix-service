package com.weizy.autofix.replay;

import com.weizy.autofix.config.AutoFixProperties;
import com.weizy.autofix.context.CodeContext;
import com.weizy.autofix.context.CodeContextProvider;
import com.weizy.autofix.ledger.FixRecordStore;
import com.weizy.autofix.ledger.FixRecordStore.FixRecord;
import com.weizy.autofix.ledger.ResolveStatus;
import com.weizy.autofix.llm.LlmClient;
import com.weizy.autofix.llm.LlmDiagnosis;
import com.weizy.autofix.patch.PatchFlow;
import com.weizy.autofix.pipeline.PatternMatcher;
import com.weizy.autofix.report.ReportWriter;
import com.weizy.autofix.signal.FingerprintAggregator;
import com.weizy.autofix.signal.SlsErrorPuller;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;

import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

/**
 * 回放入口契约 + 四条边界(不推卡片/不进 pattern_case/不写台账/独立报告)。
 *
 * pattern_case 与远端的边界钉在 {@code PatchFlowDryRunBoundaryTest}(那才是它们的执行点),
 * 这里钉的是回放通道自己的三件事: pipelineDryRun 恒为 true、台账只读、报告落在独立目录。
 */
class PatchReplayServiceTest {

    private static final String AF = "AF-20261103-900";
    private static final String SVC = "demo-service";
    private static final String DIFF = "--- a/Foo.java\n+++ b/Foo.java\n@@ -1 +1 @@\n-x\n+y\n";

    @TempDir
    Path workdir;

    private final AutoFixProperties props = new AutoFixProperties();
    private final FixRecordStore ledger = mock(FixRecordStore.class);
    private final ReportWriter reportWriter = mock(ReportWriter.class);
    private final CodeContextProvider contextProvider = mock(CodeContextProvider.class);
    private final PatternMatcher patternMatcher = mock(PatternMatcher.class);
    private final LlmClient llmClient = mock(LlmClient.class);
    private final PatchFlow patchFlow = mock(PatchFlow.class);

    private PatchReplayService service;
    private Path base;

    @BeforeEach
    void setUp() throws Exception {
        props.setWorkdir(workdir.toString());
        props.getPatch().setMode("dry-run");
        props.getRepos().put(SVC, workdir.resolve("repo").toString());

        Path dryrunDir = workdir.resolve("reports").resolve("dryrun");
        Files.createDirectories(dryrunDir);
        base = dryrunDir.resolve(AF + ".md");
        Files.writeString(base, "# " + AF + " 回放底稿\n");

        when(reportWriter.reportDir(true)).thenReturn(dryrunDir);
        when(reportWriter.reportDir(false)).thenReturn(workdir.resolve("reports"));
        when(reportWriter.write(anyString(), any(), any(), any(), anyString(), anyBoolean())).thenReturn(base);
        when(contextProvider.build(any())).thenReturn(CodeContext.builder()
                .repoName(SVC).repoPath(props.getRepos().get(SVC))
                .gitVersion("master@abc1234").lineVerified(true).build());
        when(patternMatcher.matchReadOnly(any())).thenReturn(Optional.empty());
        when(llmClient.diagnose(any(), any(), any())).thenReturn(Optional.of(diagnosis()));
        // 只放行"有诊断且具备补丁资格": 其余组合按 Mockito 默认 false, 正好是真实语义
        when(patchFlow.shouldReplay(true, true)).thenReturn(true);
        when(patchFlow.run(anyString(), anyString(), any(), any(), any(), any(), anyBoolean(), anyBoolean()))
                .thenReturn(new PatchFlow.PatchFlowResult("PATCHED", "SEMI", null, null, 2, null, "1 文件, +1 行"));

        // puller 用真身: parse() 是纯文本解析, 用 mock 就把"报告原文能否还原成事件"这条链路测空了
        service = new PatchReplayService(ledger, props, reportWriter, contextProvider,
                patternMatcher, llmClient, patchFlow, new SlsErrorPuller(props));
    }

    private LlmDiagnosis diagnosis() {
        LlmDiagnosis d = new LlmDiagnosis();
        d.setRootCause("未判空");
        d.setConfidence("high");
        d.setPatch(DIFF);
        return d;
    }

    private FixRecord record(String reportPath) {
        return new FixRecord(AF, "fp-" + AF, SVC, "生产(172.16.1.2)",
                "java.lang.NullPointerException", "FooServiceImpl.java:88",
                "com.xiaoluyy.demo.FooServiceImpl#doWork", 7, 2,
                1_700_000_000L, 1_700_000_600L, "空指针: 未判空", "high",
                ResolveStatus.OPEN, "PUSHED", reportPath,
                0L, "测试数据", 1_700_000_000L, 1_700_000_600L);
    }

    private void stubLedger(FixRecord r) {
        when(ledger.byAfNo(AF)).thenReturn(Optional.of(r));
    }

    // ==================== 边界: 强制 dry-run + 台账只读 ====================

    @Test
    void forcesDryRunFlagAndNeverWritesLedger() {
        stubLedger(record(null));

        PatchReplayService.ReplayResult r = service.replay(AF);

        assertEquals("PATCHED", r.outcome());
        assertTrue(r.patchAttempted());
        ArgumentCaptor<Boolean> dryRun = ArgumentCaptor.forClass(Boolean.class);
        ArgumentCaptor<Boolean> lineVerified = ArgumentCaptor.forClass(Boolean.class);
        verify(patchFlow).run(eq(AF), eq(SVC), any(), eq(DIFF), any(), any(),
                lineVerified.capture(), dryRun.capture());
        assertTrue(dryRun.getValue(), "pipelineDryRun 必须恒为 true —— 这是'强制 dry-run'的唯一落点");
        // 客观闸信号必须原值透传: setUp 里 CodeContext 造的 lineVerified(true)。
        // 回放走的就是真实流水线同一套判据, 漏传会使回放里的 PASSED
        // 比生产更严(永远 false), 拿回放结果当验收依据就会误判
        assertTrue(lineVerified.getValue(), "ctx.isLineVerified() 必须原值传给 PatchFlow");
        // 台账只读: 除了按工单号查一次, 不该有任何写入(不写 patch 列/不改状态/不 bump 计数)
        verify(ledger).byAfNo(AF);
        verifyNoMoreInteractions(ledger);
    }

    @Test
    void replayServiceHoldsNoCardCollaborator() {
        // 边界①"不推卡片"的结构性保证: 回放服务连卡片协作者都不持有。
        // 将来谁想加推送必须先改构造器, 那时这条测试先红, 逼他回来读类注释里的四条边界
        for (Field f : PatchReplayService.class.getDeclaredFields()) {
            assertFalse(f.getType().getSimpleName().contains("Card"),
                    "回放不该持有卡片协作者: " + f.getName());
        }
    }

    @Test
    void reportLandsInDryRunDirWithImmutableSnapshot() throws Exception {
        stubLedger(record(null));

        PatchReplayService.ReplayResult r = service.replay(AF);

        // 底稿必须按 dry-run 落盘(reports/dryrun/), 与原工单报告目录隔离
        verify(reportWriter).write(eq(AF), any(), any(), any(), anyString(), eq(true));
        assertTrue(r.reportPath().contains("reports/dryrun"));
        // 回放说明 + 回放结论两节都追加进底稿(补丁链路的证据链小节由 PatchFlow 自己追加)
        verify(reportWriter, times(2)).appendSection(eq(AF), eq(true), anyString());
        // 快照: 底稿会被下一次回放覆盖, 快照才是可对比的留存
        assertNotNull(r.snapshotPath());
        assertTrue(r.snapshotPath().contains("reports/replay"));
        assertTrue(Files.isRegularFile(Path.of(r.snapshotPath())));
    }

    // ==================== 准入与通道级失败 ====================

    @Test
    void notEligibleWhenDiagnosisMissing() {
        when(llmClient.diagnose(any(), any(), any())).thenReturn(Optional.empty());
        stubLedger(record(null));

        PatchReplayService.ReplayResult r = service.replay(AF);

        assertEquals("NOT_ELIGIBLE", r.outcome());
        assertFalse(r.patchAttempted());
        assertTrue(r.note().contains("诊断"));
        verify(patchFlow, never()).run(any(), any(), any(), any(), any(), any(), anyBoolean(), anyBoolean());
    }

    @Test
    void refusedWhenPatchModeOff() {
        props.getPatch().setMode("off");
        stubLedger(record(null));

        PatchReplayService.ReplayResult r = service.replay(AF);

        assertEquals("REFUSED", r.outcome());
        assertTrue(r.error().contains("patch.mode=off"));
        // off 时连 LLM 都不该调(那是白花 token), 报告也不该落
        verify(llmClient, never()).diagnose(any(), any(), any());
        verify(patchFlow, never()).run(any(), any(), any(), any(), any(), any(), anyBoolean(), anyBoolean());
        verify(reportWriter, never()).write(anyString(), any(), any(), any(), anyString(), anyBoolean());
    }

    @Test
    void notFoundWhenLedgerHasNoSuchTicket() {
        when(ledger.byAfNo("AF-NOPE")).thenReturn(Optional.empty());

        PatchReplayService.ReplayResult r = service.replay("AF-NOPE");

        assertEquals("NOT_FOUND", r.outcome());
        assertEquals("AF-NOPE", r.afNo());
        assertNotNull(r.error());
        verify(llmClient, never()).diagnose(any(), any(), any());
        verify(patchFlow, never()).run(any(), any(), any(), any(), any(), any(), anyBoolean(), anyBoolean());
    }

    @Test
    void singleFlightRejectsConcurrentReplay() {
        stubLedger(record(null));
        // 在补丁链路执行中发起第二条回放, 必须被单飞闸门挡下。
        // 注意挡的理由已经变了(2026-11-09): 原本写的是"同一服务共享 worktree",
        // 而 worktree 路径现在带 afNo+runId 已经不再共享——但闸门仍然必要:
        // 两条并发回放会烧两份 LLM token、往同一份报告里交错追加章节。
        // 另外它只管**回放 vs 回放**; 回放 vs 定时流水线的隔离靠 worktree 唯一路径。
        when(patchFlow.run(anyString(), anyString(), any(), any(), any(), any(), anyBoolean(), anyBoolean()))
                .thenAnswer(inv -> {
                    PatchReplayService.ReplayResult nested = service.replay("AF-NESTED");
                    assertEquals("BUSY", nested.outcome());
                    assertNotNull(nested.error());
                    return new PatchFlow.PatchFlowResult("PATCHED", "SEMI", null, null, 1, null, "1 文件, +1 行");
                });

        PatchReplayService.ReplayResult r = service.replay(AF);

        assertEquals("PATCHED", r.outcome());
    }

    // ==================== 现场重建 ====================

    @Test
    void hydratesFromOriginalReportEvidence() throws Exception {
        Path origin = workdir.resolve("origin-report.md");
        Files.writeString(origin, sampleReport());
        stubLedger(record(origin.toString()));

        PatchReplayService.ReplayResult r = service.replay(AF);

        assertEquals("REPORT_RAW", r.hydration());
        ArgumentCaptor<FingerprintAggregator.AggregatedError> cap =
                ArgumentCaptor.forClass(FingerprintAggregator.AggregatedError.class);
        verify(contextProvider).build(cap.capture());
        FingerprintAggregator.AggregatedError agg = cap.getValue();
        // 完整堆栈被还原成业务帧: 代码切片与版本择优才有输入(台账合成路径给不出这些)
        assertEquals(2, agg.callChain().size());
        assertEquals("java.lang.NullPointerException", agg.getLast().getExceptionType());
        assertEquals("空指针异常消息", agg.getLast().getExceptionMsg());
        // 指纹与频次取台账值, 不重算(重算一旦口径漂移, 回放结论就对不上这条工单)
        assertEquals("fp-" + AF, agg.getFingerprint());
        assertEquals(7, agg.getCount());
        assertEquals(1_700_000_000L, agg.getFirstSeen());
    }

    @Test
    void fallsBackToLedgerFieldsWhenReportMissing() {
        stubLedger(record(workdir.resolve("gone.md").toString()));

        PatchReplayService.ReplayResult r = service.replay(AF);

        assertEquals("LEDGER", r.hydration());
        assertTrue(r.hydrationDetail().contains("证据弱于生产"));
        ArgumentCaptor<FingerprintAggregator.AggregatedError> cap =
                ArgumentCaptor.forClass(FingerprintAggregator.AggregatedError.class);
        verify(contextProvider).build(cap.capture());
        // anchor_key + location 反推出一条业务帧, 代码切片仍能按方法名定位
        assertEquals(List.of("com.xiaoluyy.demo.FooServiceImpl.doWork(FooServiceImpl.java:88)"),
                cap.getValue().callChain());
    }

    @Test
    void syntheticFrameDropsUntrustedLineNumber() {
        // 文件名与锚点类一致: 行号可信, 保留(版本择优要用它打分)
        assertEquals("com.xiaoluyy.demo.FooServiceImpl.doWork(FooServiceImpl.java:88)",
                PatchReplayService.syntheticFrame("com.xiaoluyy.demo.FooServiceImpl#doWork",
                        "FooServiceImpl.java", 88));
        // location 是全局异常处理器的打点位置: 那个行号属于另一个类, 喂进去会污染版本择优
        assertEquals("com.xiaoluyy.cloudmanageapi.biz.impl.WeChatPatientBizServiceImpl.getPatientList"
                        + "(WeChatPatientBizServiceImpl.java)",
                PatchReplayService.syntheticFrame(
                        "com.xiaoluyy.cloudmanageapi.biz.impl.WeChatPatientBizServiceImpl#getPatientList",
                        "CloudManageApiExceptionHandler.java", 29));
        // 内部类: 源码文件按外部类命名(与 StackFrames.parse 同口径)
        assertEquals("com.x.Outer$Inner.run(Outer.java)",
                PatchReplayService.syntheticFrame("com.x.Outer$Inner#run", null, 0));
        assertNull(PatchReplayService.syntheticFrame(null, "A.java", 1));
        assertNull(PatchReplayService.syntheticFrame("老数据没有锚点", "A.java", 1));
    }

    @Test
    void extractEvidenceOnlyAcceptsClosedFence() {
        assertEquals("raw line", PatchReplayService.extractEvidence(
                "## 错误证据\n\n```\nraw line\n```\n\n## 聚合信息\n"));
        assertNull(PatchReplayService.extractEvidence(null));
        assertNull(PatchReplayService.extractEvidence("# 报告\n没有证据块\n"));
        assertNull(PatchReplayService.extractEvidence("## 错误证据\n\n```\n未闭合\n"));
    }

    /** 与 ReportWriter.buildReport 同构的最小样本(错误证据块 + 后续小节) */
    private String sampleReport() {
        return """
                # AF-20261103-900 诊断报告

                ## 错误证据

                ```
                2026-11-03 17:03:15.088 [http-nio-8817-exec-4] ERROR c.x.d.FooServiceImpl [FooServiceImpl.java : 88] - logId:00045-172.16.1.2_47c8816e, doWork failed
                java.lang.NullPointerException: 空指针异常消息
                        at com.xiaoluyy.demo.FooServiceImpl.doWork(FooServiceImpl.java:88)
                        at com.xiaoluyy.demo.FooController.call(FooController.java:29)
                        at java.base/java.lang.reflect.Method.invoke(Method.java:568)
                ```

                ## 聚合信息

                - 指纹: `fp-AF-20261103-900`
                """;
    }
}
