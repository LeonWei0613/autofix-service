package com.weizy.autofix.detect;

import com.weizy.autofix.config.AutoFixProperties;
import com.weizy.autofix.signal.ErrorEvent;
import com.weizy.autofix.signal.FingerprintAggregator;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 三信号判定的裁决规则。用例直接取自干跑首夜实证数据:
 * 4 条噪声(短命聚集)与 1 条反例(同类型持续 226 分钟的真故障)——
 * 判定器必须放过反例, 这是"延迟确认而非类型豁免"的核心约束。
 *
 * 时间单位陷阱的回归: 时间戳是 epoch 秒, span 换算必须 ÷60;
 * 曾经写成 ÷60000(毫秒假设), 10 分钟会被算成 0 分钟, 长故障全部漏判。
 */
class TransiencyDetectorTest {

    private final TransiencyDetector detector = new TransiencyDetector(new AutoFixProperties());

    /** spanSec 是首末事件差(秒); 事件时间锚在"刚才", 不影响 span 判定 */
    private static FingerprintAggregator.AggregatedError agg(String exception, String file, long spanSec) {
        long last = System.currentTimeMillis() / 1000;
        ErrorEvent e = ErrorEvent.builder()
                .logstore("cloudonlineapi")
                .exceptionType(exception)
                .file(file)
                .line(285)
                .timestamp(last)
                .build();
        FingerprintAggregator.AggregatedError a = new FingerprintAggregator.AggregatedError();
        a.setFingerprint("fp-" + exception + "-" + spanSec);
        a.setFirst(e);
        a.setLast(e);
        a.setCount(3);
        a.setFirstSeen(last - spanSec);
        a.setLastSeen(last);
        return a;
    }

    @Test
    void firstNightThriftNoiseIsSuspectedWithHighConfidence() {
        // AF-20261029-569 形态: TTransportException + ClientProxy + span 10 秒
        TransiencyDetector.Verdict v = detector.verdict(
                agg("org.apache.thrift.transport.TTransportException", "ClientProxy.java", 10));
        assertTrue(v.suspected());
        assertTrue(v.frameworkHit());
        assertEquals("高", v.confidence());
    }

    @Test
    void serviceNotReadyNoiseIsSuspected() {
        // AF-20261029-571 形态: ServiceConfigurationError + AbstractNonblockingServer + span 25 秒
        TransiencyDetector.Verdict v = detector.verdict(
                agg("java.util.ServiceConfigurationError", "AbstractNonblockingServer.java", 25));
        assertTrue(v.suspected());
        assertTrue(v.frameworkHit());
    }

    @Test
    void persistentSameTypeFaultIsNotSuspected() {
        // AF-20261022-732 反例: 同类型 TTransportException 但持续 226 分钟 —— 真故障必须推
        TransiencyDetector.Verdict v = detector.verdict(
                agg("org.apache.thrift.transport.TTransportException", "ClientProxy.java", 226 * 60L));
        assertFalse(v.suspected());
    }

    @Test
    void businessNpeShortSpanNotSuspected() {
        // 信号 A 硬条件: 业务 NPE span 再短也不是发版噪声
        TransiencyDetector.Verdict v = detector.verdict(
                agg("java.lang.NullPointerException", "OrderServiceImpl.java", 5));
        assertFalse(v.suspected());
    }

    @Test
    void spanBoundaryAtLimitIsExcluded() {
        // 时间单位回归: span 恰好 10 分钟(600 秒)不算疑似(600秒÷60=10 >= 10)。
        // 若换算误用 ÷60000, 此处会算成 0 分钟而误判疑似 —— 本用例就是钉死那颗钉子
        TransiencyDetector.Verdict v = detector.verdict(
                agg("org.apache.thrift.transport.TTransportException", "ClientProxy.java", 600));
        assertFalse(v.suspected());
    }

    @Test
    void spanJustUnderLimitIsSuspected() {
        // 599 秒 = 9 分钟 < 10 → 疑似(上边界邻域)
        TransiencyDetector.Verdict v = detector.verdict(
                agg("java.net.ConnectException", "ClientProxy.java", 599));
        assertTrue(v.suspected());
    }

    @Test
    void disabledSwitchAlwaysNotSuspected() {
        AutoFixProperties props = new AutoFixProperties();
        props.getTransiency().setEnabled(false);
        TransiencyDetector off = new TransiencyDetector(props);
        assertFalse(off.enabled());
        assertFalse(off.verdict(
                agg("org.apache.thrift.transport.TTransportException", "ClientProxy.java", 10)).suspected());
    }

    @Test
    void businessLocationStillSuspectedWithMediumConfidence() {
        // 信号 C 是软条件: 业务代码位置的连接异常同样疑似, 只是置信"中"
        TransiencyDetector.Verdict v = detector.verdict(
                agg("java.net.ConnectException", "OrderServiceImpl.java", 30));
        assertTrue(v.suspected());
        assertFalse(v.frameworkHit());
        assertEquals("中", v.confidence());
    }

    @Test
    void missingExceptionTypeNotSuspected() {
        // 防御: 异常类型缺失(解析失败的脏数据)不能 NPE 也不能疑似
        TransiencyDetector.Verdict v = detector.verdict(agg(null, "ClientProxy.java", 10));
        assertFalse(v.suspected());
    }
}
