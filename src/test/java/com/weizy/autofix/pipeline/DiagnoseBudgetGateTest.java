package com.weizy.autofix.pipeline;

import com.weizy.autofix.card.CardBuilder;
import com.weizy.autofix.card.DingTalkCardSender;
import com.weizy.autofix.config.AutoFixProperties;
import com.weizy.autofix.context.CodeContext;
import com.weizy.autofix.context.CodeContextProvider;
import com.weizy.autofix.detect.TransiencyDetector;
import com.weizy.autofix.exempt.ExemptScope;
import com.weizy.autofix.exempt.ExemptionStore;
import com.weizy.autofix.ledger.FixRecordStore;
import com.weizy.autofix.ledger.Pattern;
import com.weizy.autofix.llm.LlmClient;
import com.weizy.autofix.patch.PatchFlow;
import com.weizy.autofix.report.ReportWriter;
import com.weizy.autofix.signal.ErrorEvent;
import com.weizy.autofix.signal.FingerprintAggregator;
import com.weizy.autofix.signal.SlsErrorPuller;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 诊断预算闸门(`autofix.pipeline.max-diagnose-per-run`)的三条语义。
 *
 * 为什么需要这道闸门: `patch.max-per-run` 只管补丁链路(worktree/mvn/MR), 而诊断与卡片推送
 * 此前**没有任何数量限制**——processOne 里三道降噪门之后, 每条新指纹都会无条件建上下文、
 * 调一次 LLM(实测约 90s / 7509 tokens)、推一张钉钉卡片。接入大流量 logstore 的首轮,
 * 8h 回看窗口一次性涌入几十个新指纹, 单轮能拖到 45 分钟, 而**卡片推送是不可逆的**。
 *
 * 三条语义失效时都不抛异常, 只是"钱花错地方"或"群被刷爆", 所以必须钉成测试:
 * ① 预算耗尽要在**建上下文之前**就短路(建上下文会按多个 git 引用逐个读文件, 也不便宜);
 * ② 豁免/延迟确认/退避这些零成本早退路径**不占预算**——实测有过连续 31 轮 100% 被豁免,
 *   若闸门位置放错或在循环前预扣名额, 真出问题时一条都诊断不了;
 * ③ 预算按命中次数降序分配, 且同次数保持原序(否则每轮分配结果随聚合顺序抖动, 无法复现)。
 */
@ExtendWith(MockitoExtension.class)
class DiagnoseBudgetGateTest {

    @Mock SlsErrorPuller puller;
    @Mock FingerprintAggregator aggregator;
    @Mock CodeContextProvider contextProvider;
    @Mock LlmClient llmClient;
    @Mock CardBuilder cardBuilder;
    @Mock DingTalkCardSender cardSender;
    @Mock ReportWriter reportWriter;
    @Mock FixRecordStore ledger;
    @Mock ExemptionStore exemptions;
    @Mock PatternMatcher patternMatcher;
    @Mock PatchFlow patchFlow;
    @Mock TransiencyDetector transiency;

    AutoFixProperties props = new AutoFixProperties();
    AutoFixPipeline pipeline;

    @BeforeEach
    void setUp() {
        pipeline = new AutoFixPipeline(props, puller, aggregator, contextProvider, llmClient,
                cardBuilder, cardSender, reportWriter, ledger, exemptions, patternMatcher,
                patchFlow, transiency);
        // 补丁预算设 0 让 tryPatch 在第一个条件就短路: 本测试只关心诊断闸门,
        // 顺带避开 patchFlow 的一堆 stub(严格模式下多余 stub 会直接判失败)
        props.getPatch().setMaxPerRun(0);
    }

    // ==================== ③ 排序策略(纯函数, 零 mock) ====================

    @Test
    void orderByDiagnosePrioritySortsByCountDescending() {
        var ordered = AutoFixPipeline.orderByDiagnosePriority(
                List.of(agg("a", 5), agg("b", 500), agg("c", 42)));
        assertEquals(List.of("b", "c", "a"), fingerprints(ordered));
    }

    @Test
    void orderByDiagnosePriorityKeepsOriginalOrderForEqualCounts() {
        var ordered = AutoFixPipeline.orderByDiagnosePriority(
                List.of(agg("a", 7), agg("b", 7), agg("c", 7)));
        // 稳定排序不是可有可无的: 同次数时若顺序随机, 预算被谁拿走每轮都在变,
        // 出现"这条为什么一直没被诊断"的疑问时根本无法复现
        assertEquals(List.of("a", "b", "c"), fingerprints(ordered));
    }

    @Test
    void orderByDiagnosePriorityDoesNotMutateInput() {
        List<FingerprintAggregator.AggregatedError> input =
                new ArrayList<>(List.of(agg("a", 1), agg("b", 9)));
        AutoFixPipeline.orderByDiagnosePriority(input);
        assertEquals(List.of("a", "b"), fingerprints(input), "原地排序会连累调用方对顺序的假设");
    }

    // ==================== ① 预算耗尽的短路位置 ====================

    @Test
    void zeroBudgetShortCircuitsBeforeContextAndLlm() {
        stubQuietPath();

        AutoFixPipeline.Result r = pipeline.processOne(agg("fp-1", 5), true, 0, 0);

        assertEquals(AutoFixPipeline.Outcome.DEFERRED, r.outcome());
        // 建上下文与 LLM 调用是这条链路上仅有的两个昂贵动作(git 多引用逐个读文件 / 90s 大模型),
        // 只挡住后者等于钱照花一半。两个都必须 never
        verify(contextProvider, never()).build(any());
        verify(llmClient, never()).diagnose(any(), any(), any());
        // 卡片是**不可逆**动作: 推出去就收不回, 顺延的指纹绝不能产生卡片
        verify(cardBuilder, never()).build(any(), any(), any(), any(), any(), any());
        verifyNoInteractions(cardSender);
    }

    @Test
    void positiveBudgetLetsDiagnosisThrough() {
        stubQuietPath();
        stubDiagnosisPath();

        AutoFixPipeline.Result r = pipeline.processOne(agg("fp-1", 5), true, 0, 1);

        assertEquals(AutoFixPipeline.Outcome.DRY_RUN, r.outcome());
        verify(llmClient, times(1)).diagnose(any(), any(), any());
    }

    // ==================== 顺延不是丢弃: 计数必须留住 ====================

    @Test
    void deferralStillAccumulatesLedgerCount() {
        when(exemptions.match(any())).thenReturn(Optional.empty());
        when(transiency.verdict(any())).thenReturn(notSuspected());
        when(ledger.latestByFingerprint("fp-1")).thenReturn(Optional.empty());
        var a = agg("fp-1", 7);

        AutoFixPipeline.Result r = pipeline.processOne(a, false, 0, 0);

        assertEquals(AutoFixPipeline.Outcome.DEFERRED, r.outcome());
        // 计数不涨的话, "这个问题已经持续报了多少次"会被闸门抹掉,
        // 等预算恢复时看到的是一条仿佛刚出现的新问题, 优先级判断跟着失真
        verify(ledger).bump("fp-1", 7, a.getLastSeen());
        verify(llmClient, never()).diagnose(any(), any(), any());
    }

    @Test
    void dryRunDeferralDoesNotTouchLedger() {
        stubQuietPath();

        pipeline.processOne(agg("fp-1", 7), true, 0, 0);

        // 试跑不写台账是全局约定(台账是降噪去重的唯一依据, 试跑写进去会压掉后续真实推送)
        verifyNoInteractions(ledger);
    }

    // ==================== ② 早退路径不占预算 ====================

    @Test
    void exemptedFingerprintDoesNotConsumeBudget() throws Exception {
        props.getPipeline().setMaxDiagnosePerRun(1);
        // 豁免那条命中 99 次, 降序排序后必然排在最前面。若闸门在豁免判定之前扣预算,
        // 它会把唯一的名额吃掉, 真正该诊断的 fp-normal 反被顺延——这是闸门位置放错的典型症状
        var exempt = agg("fp-exempt", 99);
        var normal = agg("fp-normal", 3);
        stubRound(List.of(exempt, normal));
        when(exemptions.match(exempt)).thenReturn(Optional.of(rule()));
        when(exemptions.match(normal)).thenReturn(Optional.empty());
        stubDiagnosisPath();

        Map<String, Object> s = pipeline.runOnce(true);

        verify(llmClient, times(1)).diagnose(any(), any(), any());
        assertEquals(1, num(s.get("exempted")));
        assertNull(s.get("deferred"), "豁免不该占用诊断预算");
    }

    @Test
    void highCountFingerprintGetsBudgetFirst() throws Exception {
        props.getPipeline().setMaxDiagnosePerRun(1);
        var rare = agg("fp-rare", 2);
        var hot = agg("fp-hot", 200);
        // 刻意按"低频在前"传入: 聚合产物的顺序取决于事件到达顺序, 与重要性无关
        stubRound(List.of(rare, hot));
        when(exemptions.match(any())).thenReturn(Optional.empty());
        stubDiagnosisPath();

        pipeline.runOnce(true);

        ArgumentCaptor<FingerprintAggregator.AggregatedError> cap =
                ArgumentCaptor.forClass(FingerprintAggregator.AggregatedError.class);
        verify(llmClient).diagnose(cap.capture(), any(), any());
        assertEquals("fp-hot", cap.getValue().getFingerprint(), "唯一的名额应给命中次数最高的指纹");
    }

    @Test
    void deferredCountAndBudgetSurfaceInSummary() throws Exception {
        props.getPipeline().setMaxDiagnosePerRun(1);
        stubRound(List.of(agg("fp-a", 30), agg("fp-b", 20), agg("fp-c", 10)));
        when(exemptions.match(any())).thenReturn(Optional.empty());
        stubDiagnosisPath();

        Map<String, Object> s = pipeline.runOnce(true);

        // 算式: 3 个指纹 - 预算 1 = 顺延 2。第一版把这里写成 1(而旁边的注释反倒写对了"其余 2 个"),
        // 与 T4 的 minGreenRounds 轮次、token 的 llmElapsedMs 累加是同一类错误:
        // 减法/累加按"直觉数字"填而不是按算式填。写断言前先把算式落成文字
        assertEquals(2, num(s.get("deferred")));
        assertEquals(1, num(s.get("diagnoseBudget")), "摘要要能回答上限是多少, 否则看不出差多少");
        verify(llmClient, times(1)).diagnose(any(), any(), any());
    }

    @Test
    void noDeferralLeavesSummaryClean() throws Exception {
        props.getPipeline().setMaxDiagnosePerRun(10);
        stubRound(List.of(agg("fp-a", 3), agg("fp-b", 2)));
        when(exemptions.match(any())).thenReturn(Optional.empty());
        stubDiagnosisPath();

        Map<String, Object> s = pipeline.runOnce(true);

        // 日常每轮只有 1~3 个指纹, 闸门根本不该出现在摘要里——它是护栏不是常态出口,
        // 常年挂着会让真正触发的那天被当成噪声忽略掉
        assertNull(s.get("deferred"));
        assertNull(s.get("diagnoseBudget"));
        verify(llmClient, times(2)).diagnose(any(), any(), any());
    }

    // ==================== 夹具 ====================

    /** 三道降噪门全放行(不豁免、非瞬时); 试跑下退避被绕过, 故不需要 stub ledger */
    private void stubQuietPath() {
        when(exemptions.match(any())).thenReturn(Optional.empty());
        when(transiency.verdict(any())).thenReturn(notSuspected());
    }

    private void stubRound(List<FingerprintAggregator.AggregatedError> aggs) throws Exception {
        when(puller.pull(anyLong(), anyLong())).thenReturn(List.of(event("chat-service")));
        when(aggregator.aggregate(any())).thenReturn(aggs);
        when(transiency.verdict(any())).thenReturn(notSuspected());
    }

    /** 从"建上下文"到"写报告"的全部桩: 走到这里说明闸门已放行 */
    private void stubDiagnosisPath() {
        when(contextProvider.build(any())).thenReturn(CodeContext.builder().build());
        when(patternMatcher.match(any())).thenReturn(Optional.<Pattern>empty());
        when(llmClient.diagnose(any(), any(), any())).thenReturn(Optional.empty());
        when(cardBuilder.build(any(), any(), any(), any(), any(), any())).thenReturn("card");
        when(reportWriter.nextDryRunNo()).thenReturn("AF-DRY-1", "AF-DRY-2", "AF-DRY-3");
        when(reportWriter.reportDir(anyBoolean()))
                .thenReturn(Path.of(System.getProperty("java.io.tmpdir")));
    }

    private TransiencyDetector.Verdict notSuspected() {
        return new TransiencyDetector.Verdict(false, false);
    }

    private ExemptionStore.Rule rule() {
        return new ExemptionStore.Rule(1L, ExemptScope.LOCATION, "com.x.Foo#*",
                "测试用豁免规则", "test", true, 0, 0L, 0L);
    }

    private ErrorEvent event(String logstore) {
        return ErrorEvent.builder()
                .logstore(logstore).level("ERROR").logger("c.x.SomeServiceImpl")
                .file("SomeServiceImpl.java").line(42).message("boom")
                .exceptionType("NullPointerException").exceptionMsg("null")
                .timestamp(1_800_000_000L).hostIp("172.16.1.2")
                .build();
    }

    private FingerprintAggregator.AggregatedError agg(String fingerprint, int count) {
        ErrorEvent e = event("chat-service");
        FingerprintAggregator.AggregatedError a = new FingerprintAggregator.AggregatedError();
        a.setFingerprint(fingerprint);
        a.setFirst(e);
        a.setLast(e);
        a.setCount(count);
        a.setFirstSeen(e.getTimestamp());
        a.setLastSeen(e.getTimestamp());
        return a;
    }

    private List<String> fingerprints(List<FingerprintAggregator.AggregatedError> aggs) {
        return aggs.stream().map(FingerprintAggregator.AggregatedError::getFingerprint).toList();
    }

    private int num(Object o) {
        return o == null ? -1 : ((Number) o).intValue();
    }
}
