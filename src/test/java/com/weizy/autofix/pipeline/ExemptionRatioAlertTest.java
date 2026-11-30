package com.weizy.autofix.pipeline;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.weizy.autofix.card.CardBuilder;
import com.weizy.autofix.card.DingTalkCardSender;
import com.weizy.autofix.config.AutoFixProperties;
import com.weizy.autofix.context.CodeContextProvider;
import com.weizy.autofix.detect.TransiencyDetector;
import com.weizy.autofix.exempt.ExemptScope;
import com.weizy.autofix.exempt.ExemptionStore;
import com.weizy.autofix.ledger.FixRecordStore;
import com.weizy.autofix.llm.LlmClient;
import com.weizy.autofix.patch.PatchFlow;
import com.weizy.autofix.report.ReportWriter;
import com.weizy.autofix.signal.ErrorEvent;
import com.weizy.autofix.signal.FingerprintAggregator;
import com.weizy.autofix.signal.SlsErrorPuller;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.when;

/**
 * 豁免占比告警只盯**未背书**的规则(遗留待办 8 的验收标准)。
 *
 * 修之前的实况: 从 2026-11-16 起每一轮都打
 * `本轮 100% 的事件(22/22)被豁免规则吞掉, 已超阈值 50%`, 其中绝大部分来自
 * PingppCoreServiceImpl 这一条**刻意**规则(支付链路由支付专人负责, 2026-10-20 确认)。
 * 一个永远红着的告警最终会被忽略, 而它本该抓的是"某条新规则悄悄吞掉真 bug"。
 *
 * 两条语义必须同时成立, 少一条都是失败:
 * ① 全是刻意豁免时不再 WARN —— 否则告警继续恒红, 等于没改;
 * ② 但仍要打一条 INFO 报数 —— 完全静默就是把这部分量变成黑洞,
 *    与告警原本要防的失效方式同构。
 *
 * 用 ListAppender 断言日志而不是只看返回值: 这条待办修的就是"日志里那条 WARN",
 * 只断言 summary 字段无法证明噪声真的消失了。
 */
@ExtendWith(MockitoExtension.class)
class ExemptionRatioAlertTest {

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
    ListAppender<ILoggingEvent> appender;
    Logger pipelineLogger;

    @BeforeEach
    void setUp() {
        pipeline = new AutoFixPipeline(props, puller, aggregator, contextProvider, llmClient,
                cardBuilder, cardSender, reportWriter, ledger, exemptions, patternMatcher,
                patchFlow, transiency, new AutoFixTierClassifier(props));
        props.getPatch().setMaxPerRun(0);
        props.getPipeline().setMaxDiagnosePerRun(10);

        pipelineLogger = (Logger) LoggerFactory.getLogger(AutoFixPipeline.class);
        appender = new ListAppender<>();
        appender.start();
        pipelineLogger.addAppender(appender);
    }

    @AfterEach
    void tearDown() {
        pipelineLogger.detachAppender(appender);
        appender.stop();
    }

    /**
     * 生产实况: 整轮 22 个事件全被支付链路那一条刻意规则吞掉。
     *
     * 修之前这里必然打一条 WARN(100% 超阈值 50%); 修之后必须只剩一条报数的 INFO。
     */
    @Test
    void deliberateExemptionAloneDoesNotTriggerRatioAlert() throws Exception {
        stubRound(22, expectedRule());

        Map<String, Object> s = pipeline.runOnce(true);

        assertEquals(22, num(s.get("exemptedEvents")), "全量口径不变: 刻意豁免的量也要可见");
        assertEquals(0, num(s.get("unexpectedExemptEvents")));
        assertTrue(messages(Level.WARN).stream().noneMatch(m -> m.contains("已超阈值")),
                "全是刻意豁免时不该再触发占比告警, 否则告警继续恒红等于没改: " + messages(Level.WARN));
        assertTrue(messages(Level.INFO).stream().anyMatch(m -> m.contains("刻意豁免") && m.contains("22")),
                "但必须留一条报数, 完全静默等于把这部分量变成黑洞: " + messages(Level.INFO));
    }

    /**
     * 反向对照: 未背书的规则吞掉整轮, 告警必须照旧响。
     *
     * 没有这条对照, 上面那个"不再 WARN"的断言可能只是因为告警整体被写坏了
     * (恒真断言比没有断言更坏——本工程问题 4 记录过这个坑)。
     */
    @Test
    void unexpectedExemptionStillTriggersRatioAlert() throws Exception {
        stubRound(22, rule(false));

        pipeline.runOnce(true);

        assertTrue(messages(Level.WARN).stream().anyMatch(m -> m.contains("已超阈值") && m.contains("100%")),
                "未背书规则吞掉整轮时必须告警: " + messages(Level.WARN));
    }

    /**
     * 混合轮次: 刻意规则吞大头、一条新规则吞少量且未过阈值 —— 不 WARN, 但两个口径都要报出来。
     * 这正是"新规则刚加进来、量还小"的阶段, 也是告警唯一还有余量去盯的对象。
     */
    @Test
    void mixedRoundAlertsOnlyOnUnexpectedShare() throws Exception {
        var pay = agg("fp-pay", 22);
        var stray = agg("fp-stray", 1);
        when(puller.pull(anyLong(), anyLong())).thenReturn(events(23));
        when(aggregator.aggregate(any())).thenReturn(List.of(pay, stray));
        when(exemptions.match(pay)).thenReturn(Optional.of(expectedRule()));
        when(exemptions.match(stray)).thenReturn(Optional.of(rule(false)));

        Map<String, Object> s = pipeline.runOnce(true);

        assertEquals(23, num(s.get("exemptedEvents")));
        assertEquals(1, num(s.get("unexpectedExemptEvents")));
        // 1/23 ≈ 4%, 远低于 50% 阈值
        assertTrue(messages(Level.WARN).stream().noneMatch(m -> m.contains("已超阈值")),
                "未背书占比低于阈值时不该告警: " + messages(Level.WARN));
        assertTrue(messages(Level.INFO).stream().anyMatch(m -> m.contains("刻意豁免(expected) 22 个")),
                "刻意部分仍要报数: " + messages(Level.INFO));
    }

    /** 阈值边界: 未背书占比恰好等于阈值时必须告警(>= 而非 >), 否则 50% 这一档会被漏掉 */
    @Test
    void unexpectedShareAtThresholdStillAlerts() throws Exception {
        props.getExempt().setAlertRatioPercent(50);
        stubRound(10, rule(false), 20);   // 20 个事件里 10 个被未背书规则吞掉 = 50%

        pipeline.runOnce(true);

        assertTrue(messages(Level.WARN).stream().anyMatch(m -> m.contains("已超阈值") && m.contains("50%")),
                "占比恰好等于阈值也要告警: " + messages(Level.WARN));
    }

    // ==================== 夹具 ====================

    /** 整轮 count 个事件全被同一条规则吞掉(复现支付链路的真实形态) */
    private void stubRound(int count, ExemptionStore.Rule rule) throws Exception {
        stubRound(count, rule, count);
    }

    private void stubRound(int aggCount, ExemptionStore.Rule rule, int eventCount) throws Exception {
        when(puller.pull(anyLong(), anyLong())).thenReturn(events(eventCount));
        when(aggregator.aggregate(any())).thenReturn(List.of(agg("fp-exempt", aggCount)));
        when(exemptions.match(any())).thenReturn(Optional.of(rule));
    }

    private List<ErrorEvent> events(int n) {
        List<ErrorEvent> out = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            out.add(ErrorEvent.builder()
                    .logstore("order-service").level("ERROR").logger("c.x.SomeServiceImpl")
                    .file("SomeServiceImpl.java").line(42).message("boom")
                    .exceptionType("NullPointerException").exceptionMsg("null")
                    .timestamp(1_800_000_000L).hostIp("172.16.1.2")
                    .build());
        }
        return out;
    }

    private FingerprintAggregator.AggregatedError agg(String fingerprint, int count) {
        ErrorEvent e = events(1).get(0);
        FingerprintAggregator.AggregatedError a = new FingerprintAggregator.AggregatedError();
        a.setFingerprint(fingerprint);
        a.setFirst(e);
        a.setLast(e);
        a.setCount(count);
        a.setFirstSeen(e.getTimestamp());
        a.setLastSeen(e.getTimestamp());
        return a;
    }

    /** 已背书的刻意豁免规则(支付链路形态) */
    private ExemptionStore.Rule expectedRule() {
        return rule(true);
    }

    private ExemptionStore.Rule rule(boolean expected) {
        return new ExemptionStore.Rule(1L, ExemptScope.LOCATION, "com.x.Pay#*",
                expected ? "支付链路刻意不参与(2026-11-10 用户确认)" : "未背书的新规则",
                "test", true, 0, 0L, 0L, expected);
    }

    /** 按级别取已格式化的日志文本; 断言用格式化后的文本才能证明人看到的到底是什么 */
    private List<String> messages(Level lvl) {
        return appender.list.stream()
                .filter(e -> e.getLevel() == lvl)
                .map(ILoggingEvent::getFormattedMessage)
                .toList();
    }

    private int num(Object o) {
        return o == null ? -1 : ((Number) o).intValue();
    }
}
