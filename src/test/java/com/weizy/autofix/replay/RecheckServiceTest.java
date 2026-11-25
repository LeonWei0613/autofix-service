package com.weizy.autofix.replay;

import com.weizy.autofix.config.AutoFixProperties;
import com.weizy.autofix.context.CodeContext;
import com.weizy.autofix.context.CodeContextProvider;
import com.weizy.autofix.ledger.FixRecordStore;
import com.weizy.autofix.ledger.FixRecordStore.FixRecord;
import com.weizy.autofix.ledger.ResolveStatus;
import com.weizy.autofix.llm.LlmClient;
import com.weizy.autofix.llm.RecheckVerdict;
import com.weizy.autofix.signal.ErrorEvent;
import com.weizy.autofix.signal.FingerprintAggregator;
import com.weizy.autofix.signal.FingerprintAggregator.AggregatedError;
import com.weizy.autofix.signal.SlsErrorPuller;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

/**
 * 定向复查通道契约:
 * ① 日志命中事实优先于 LLM 推测; ② 无命中不等于已修复; ③ 台账/豁免规则/卡片零副作用;
 * ④ 报告落独立 recheck 目录; ⑤ 批量与时间窗有闸门。
 */
class RecheckServiceTest {

    private static final String AF = "AF-20261125-900";
    private static final String SVC = "demo-service";

    @TempDir
    Path workdir;

    private final AutoFixProperties props = new AutoFixProperties();
    private final FixRecordStore ledger = mock(FixRecordStore.class);
    private final SlsErrorPuller puller = mock(SlsErrorPuller.class);
    private final CodeContextProvider contextProvider = mock(CodeContextProvider.class);
    private final LlmClient llmClient = mock(LlmClient.class);
    private final PatchReplayService replayService = mock(PatchReplayService.class);

    private RecheckService service;
    private ErrorEvent event;
    private FixRecord record;

    @BeforeEach
    void setUp() throws Exception {
        props.setWorkdir(workdir.toString());
        props.getRepos().put(SVC, workdir.resolve("repo").toString());
        service = new RecheckService(ledger, props, puller, new FingerprintAggregator(props),
                contextProvider, llmClient, replayService);

        long now = System.currentTimeMillis() / 1000;
        event = ErrorEvent.builder()
                .logstore(SVC)
                .raw("2026-11-25 10:00:00.000 [http] ERROR c.x.d.FooServiceImpl [FooServiceImpl.java : 88] - doWork failed\n"
                        + "java.lang.NullPointerException: boom\n"
                        + "\tat com.xiaoluyy.demo.FooServiceImpl.doWork(FooServiceImpl.java:88)")
                .timestamp(now)
                .timeText(SlsErrorPuller.format(now))
                .level("ERROR")
                .logger("c.x.d.FooServiceImpl")
                .file("FooServiceImpl.java")
                .line(88)
                .message("doWork failed")
                .exceptionType("java.lang.NullPointerException")
                .exceptionMsg("boom")
                .businessFrames(List.of("com.xiaoluyy.demo.FooServiceImpl.doWork(FooServiceImpl.java:88)"))
                .stackLines(List.of("at com.xiaoluyy.demo.FooServiceImpl.doWork(FooServiceImpl.java:88)"))
                .build();
        AggregatedError agg = new FingerprintAggregator(props).aggregate(List.of(event)).get(0);
        record = new FixRecord(AF, agg.getFingerprint(), SVC, "生产(172.16.1.2)",
                "java.lang.NullPointerException", "FooServiceImpl.java:88", agg.anchorKey(),
                7, 2, now - 86400, now - 3600, "空指针: 未判空", "high",
                ResolveStatus.EXEMPTED, "PUSHED", null, 0L, "历史功能豁免",
                now - 86400, now - 3600);

        when(ledger.byAfNo(AF)).thenReturn(Optional.of(record));
        when(contextProvider.build(any())).thenReturn(CodeContext.builder()
                .repoName(SVC).repoPath(props.getRepos().get(SVC))
                .gitVersion("master@abc1234").lineVerified(true)
                .slices(List.of(slice())).build());
        when(replayService.hydrate(any())).thenReturn(
                new PatchReplayService.Hydration(event, "REPORT_RAW", "测试重建"));
    }

    private CodeContext.CodeSlice slice() {
        return CodeContext.CodeSlice.builder()
                .className("FooServiceImpl")
                .file("src/main/java/com/x/demo/FooServiceImpl.java")
                .methodName("doWork")
                .startLine(80)
                .code("public void doWork() {\n    // 当前代码\n}\n")
                .lineMatched(true)
                .build();
    }

    private RecheckVerdict verdict(String v, String action, String confidence) {
        RecheckVerdict x = new RecheckVerdict();
        x.setVerdict(v);
        x.setRecommendedAction(action);
        x.setConfidence(confidence);
        x.setReason("测试理由");
        return x;
    }

    @Test
    void recentHitsOverrideLlmAndNeverWriteLedger() throws Exception {
        when(puller.pullLogstore(eq(SVC), anyLong(), anyLong())).thenReturn(List.of(event));
        // LLM 即使说已修复, 客观命中也必须把结论压回 STILL_PRESENT
        when(llmClient.recheck(anyString())).thenReturn(Optional.of(verdict("LIKELY_FIXED", "MARK_RESOLVED", "high")));

        RecheckService.RecheckBatch batch = service.recheck(List.of(AF), "7d", true);

        assertEquals("OK", batch.outcome());
        RecheckService.RecheckResult r = batch.results().get(0);
        assertEquals("STILL_PRESENT", r.verdict());
        assertEquals(1, r.recentHits());
        assertEquals("MANUAL_REVIEW", r.recommendedAction());
        assertTrue(r.diagnosed());
        assertNotNull(r.reportPath());
        assertTrue(r.reportPath().contains("reports/recheck"));
        assertTrue(Files.isRegularFile(Path.of(r.reportPath())));
        assertTrue(Files.readString(Path.of(r.reportPath())).contains("边界声明"));
        // 台账只读: 除了按工单号查一次, 不该有任何写入
        verify(ledger).byAfNo(AF);
        verifyNoMoreInteractions(ledger);
    }

    @Test
    void noRecentHitsWithCodeEvidenceCanSuggestResolved() throws Exception {
        when(puller.pullLogstore(eq(SVC), anyLong(), anyLong())).thenReturn(List.of());
        when(llmClient.recheck(anyString())).thenReturn(Optional.of(verdict("LIKELY_FIXED", "MARK_RESOLVED", "high")));

        RecheckService.RecheckBatch batch = service.recheck(List.of(AF), "7d", true);

        RecheckService.RecheckResult r = batch.results().get(0);
        assertEquals("LIKELY_FIXED", r.verdict());
        assertEquals("MARK_RESOLVED", r.recommendedAction());
        assertEquals(0, r.recentHits());
        assertEquals("REPORT_RAW", r.evidenceSource());
        verify(replayService).hydrate(record);
        verify(ledger).byAfNo(AF);
        verifyNoMoreInteractions(ledger);
    }

    @Test
    void diagnoseFalseSkipsLlmAndDoesNotClaimFixed() throws Exception {
        when(puller.pullLogstore(eq(SVC), anyLong(), anyLong())).thenReturn(List.of());

        RecheckService.RecheckBatch batch = service.recheck(List.of(AF), "24h", false);

        RecheckService.RecheckResult r = batch.results().get(0);
        assertEquals("NO_RECENT_HITS", r.verdict());
        assertEquals("MANUAL_REVIEW", r.recommendedAction());
        assertFalse(r.diagnosed());
        verify(llmClient, never()).recheck(anyString());
    }

    @Test
    void notFoundDoesNotPullSls() throws Exception {
        when(ledger.byAfNo("AF-NOPE")).thenReturn(Optional.empty());

        RecheckService.RecheckBatch batch = service.recheck(List.of("AF-NOPE"), "7d", true);

        assertEquals("OK", batch.outcome());
        assertEquals("NOT_FOUND", batch.results().get(0).verdict());
        assertNotNull(batch.results().get(0).error());
        verify(puller, never()).pullLogstore(anyString(), anyLong(), anyLong());
        verify(llmClient, never()).recheck(anyString());
    }

    @Test
    void singleFlightRejectsConcurrentRecheck() throws Exception {
        when(puller.pullLogstore(eq(SVC), anyLong(), anyLong())).thenReturn(List.of());
        when(llmClient.recheck(anyString())).thenAnswer(inv -> {
            RecheckService.RecheckBatch nested = service.recheck(List.of(AF), "7d", true);
            assertEquals("BUSY", nested.outcome());
            assertNotNull(nested.error());
            return Optional.of(verdict("NO_RECENT_HITS", "MANUAL_REVIEW", "low"));
        });

        RecheckService.RecheckBatch batch = service.recheck(List.of(AF), "7d", true);

        assertEquals("OK", batch.outcome());
    }

    @Test
    void batchLimitAndWindowAreGuarded() {
        List<String> six = List.of("AF-1", "AF-2", "AF-3", "AF-4", "AF-5", "AF-6");
        assertEquals("REFUSED", service.recheck(six, "7d", false).outcome());
        assertEquals("REFUSED", service.recheck(List.of(AF), "31d", false).outcome());
        assertEquals("REFUSED", service.recheck(List.of(AF), "abc", false).outcome());
        assertEquals("REFUSED", service.recheck(List.of(), "7d", false).outcome());
    }

    @Test
    void windowParserAcceptsSupportedUnits() {
        assertEquals(7 * 24 * 3600, RecheckService.parseWindowSeconds("7d"));
        assertEquals(24 * 3600, RecheckService.parseWindowSeconds("24h"));
        assertEquals(30 * 60, RecheckService.parseWindowSeconds("30m"));
        assertEquals(RecheckService.DEFAULT_WINDOW_SECONDS, RecheckService.parseWindowSeconds(""));
        assertEquals(-1, RecheckService.parseWindowSeconds("0d"));
        assertEquals(-1, RecheckService.parseWindowSeconds("31d"));
        assertEquals(-1, RecheckService.parseWindowSeconds("10s"));
    }

    @Test
    void matchesByAnchorWhenFingerprintDiffers() {
        AggregatedError other = AggregatedError.ofReplay("another-fingerprint", event,
                1, event.getTimestamp(), event.getTimestamp(), "生产");
        assertTrue(RecheckService.matches(other, record));
    }

    @Test
    void recheckServiceHoldsNoCardCollaborator() {
        for (Field f : RecheckService.class.getDeclaredFields()) {
            assertFalse(f.getType().getSimpleName().contains("Card"),
                    "复查不该持有卡片协作者: " + f.getName());
        }
    }
}