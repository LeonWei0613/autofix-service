package com.weizy.autofix.llm;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * TokenMeter 的累加与生命周期语义。
 *
 * 这里测的不是"加法对不对"(那太显然), 而是 ThreadLocal 方案的三个失效形态:
 * 漏清理导致任务间串味、零调用刷噪声、跨线程污染。三者都不会抛异常,
 * 只会让日志里的数字悄悄变错——而错误的成本数字比没有数字更危险。
 */
class TokenMeterTest {

    private static TokenUsage usage(long in, long out) {
        return new TokenUsage(in, out, in + out, true);
    }

    @AfterEach
    void tearDown() {
        // 兜底清理: 断言失败的用例会跳过自己的 end(), 残留会污染下一个用例
        TokenMeter.end();
    }

    @Test
    void zeroCallTaskIsSilent() {
        TokenMeter.begin("fp-hash-no-llm");

        // 豁免/退避/观察态三条早退路径一次 LLM 都不调。它们照样 begin+end,
        // 但绝不能打汇总——首夜实测一轮 155 个事件里 94% 被豁免,
        // 若每条都结算就是上百行 "0 tokens", 真正花钱的几条会被彻底淹掉
        assertNull(TokenMeter.end(), "零调用应静默, 否则早退路径会刷屏");
        assertFalse(TokenMeter.isActive());
    }

    @Test
    void endAlwaysClearsThreadLocal() {
        TokenMeter.begin("AF-1");
        TokenMeter.record(LlmStage.DIAGNOSE, usage(100, 10), 50);

        assertNotNull(TokenMeter.end());

        // 调度线程是复用的: 漏 remove 会让下一条工单继承本条计数,
        // 表现为"第一条 token 特别高、后面越来越离谱", 而日志上没有任何异常
        assertFalse(TokenMeter.isActive(), "end() 后 ThreadLocal 必须已清理");
        assertNull(TokenMeter.end(), "重复 end() 应当安全(幂等), 不能抛出或返回上一次的残留");
    }

    @Test
    void recordWithoutBeginIsNoOp() {
        // /test/llm 直连 ping 时没有任务边界; 计量不该因此抛异常,
        // 观测能力缺失绝不能反过来弄坏主链路
        TokenMeter.record(LlmStage.PING, usage(30, 5), 100);
        TokenMeter.record(LlmStage.DIAGNOSE, null, 100);
        TokenMeter.record(null, usage(1, 1), 100);

        assertFalse(TokenMeter.isActive());
        assertNull(TokenMeter.end());
    }

    @Test
    void staleTaskDoesNotLeakIntoNextTask() {
        TokenMeter.begin("AF-stale");
        TokenMeter.record(LlmStage.DIAGNOSE, usage(5000, 500), 900);
        // 故意不 end(): 模拟调用方漏了 finally

        TokenMeter.begin("AF-next");
        TokenMeter.record(LlmStage.REVIEW, usage(100, 20), 30);
        TokenMeter.Summary s = TokenMeter.end();

        // begin 会把残留任务强制结算并 WARN(那笔消耗不能凭空消失),
        // 但绝不能把残留的数字合并进新任务——否则每条工单的账都对不上
        assertEquals("AF-next", s.taskKey());
        assertEquals(1, s.calls(), "残留任务的调用次数泄漏进了新任务");
        assertEquals(100, s.promptTokens(), "残留任务的 token 泄漏进了新任务");
        assertEquals(120, s.totalTokens());
    }

    @Test
    void renameReplacesFingerprintWithTicketNo() {
        TokenMeter.begin("svc#com.x.Foo.bar@a1b2c3d4");
        TokenMeter.record(LlmStage.DIAGNOSE, usage(100, 10), 50);

        // AutoFixPipeline 里 afNo 要等豁免/退避判定之后才生成, begin 时只有指纹
        TokenMeter.rename("AF-20261105-604");
        TokenMeter.rename(null);
        TokenMeter.rename("  ");

        assertEquals("AF-20261105-604", TokenMeter.end().taskKey(),
                "空/空白标识不该把已有的工单号冲掉");
    }

    @Test
    void missingUsageTrackedSeparatelyFromZeroCost() {
        TokenMeter.begin("AF-missing");
        TokenMeter.record(LlmStage.DIAGNOSE, usage(1000, 100), 500);
        TokenMeter.record(LlmStage.REVIEW, TokenUsage.MISSING, 400);
        TokenMeter.record(LlmStage.REVISE, usage(2000, 200), 600);

        TokenMeter.Summary s = TokenMeter.end();
        assertEquals(3, s.calls());
        assertEquals(3000, s.promptTokens());
        assertEquals(1, s.missingUsage(), "缺 usage 的那次必须单独计数, 否则总账偏低却无人知晓");
        assertEquals(1500, s.llmElapsedMs(), "净耗时应含缺 usage 的那次调用");
    }

    @Test
    void stageDetailFollowsDeclarationOrder() {
        TokenMeter.begin("AF-order");
        // 故意逆序记录, 验证输出仍按 enum 声明顺序(与链路时序一致, 便于阅读)
        TokenMeter.record(LlmStage.REVISE, usage(10, 1), 1);
        TokenMeter.record(LlmStage.DIAGNOSE, usage(20, 2), 1);
        TokenMeter.record(LlmStage.REVIEW, usage(30, 3), 1);

        String detail = TokenMeter.end().stageDetail();
        assertTrue(detail.indexOf("诊断") < detail.indexOf("审查"), detail);
        assertTrue(detail.indexOf("审查") < detail.indexOf("修订"), detail);
    }

    @Test
    void meterIsIsolatedBetweenThreads() throws Exception {
        TokenMeter.begin("scheduled-thread-task");
        TokenMeter.record(LlmStage.DIAGNOSE, usage(100, 10), 50);

        AtomicReference<TokenMeter.Summary> other = new AtomicReference<>();
        Thread httpThread = new Thread(() -> {
            // @Scheduled 线程与 HTTP 请求线程(/run/now、patch-replay)是不同线程,
            // 这个隔离性是"用 ThreadLocal 按任务归集"整个方案成立的前提
            TokenMeter.record(LlmStage.REVIEW, usage(9999, 9999), 1);
            other.set(TokenMeter.end());
        });
        httpThread.start();
        httpThread.join();

        assertNull(other.get(), "别的线程未 begin, 不该看到也不该结算本线程的任务");
        TokenMeter.Summary s = TokenMeter.end();
        assertEquals(1, s.calls(), "跨线程串味: 本线程被别的线程的 record 污染");
        assertEquals(110, s.totalTokens());
    }

    @Test
    void tallyAccumulatesTasksAndIgnoresNull() {
        TokenMeter.Tally tally = new TokenMeter.Tally();
        assertTrue(tally.isEmpty());

        tally.add(null);   // 零调用任务(豁免路径)会返回 null, 不该被当成一个任务计数
        assertTrue(tally.isEmpty(), "null 汇总不该让轮级统计从 0 变成 1 个任务");
        assertEquals(0, tally.tasks());

        TokenMeter.begin("AF-a");
        TokenMeter.record(LlmStage.DIAGNOSE, usage(1000, 100), 500);
        tally.add(TokenMeter.end());

        TokenMeter.begin("AF-b");
        TokenMeter.record(LlmStage.DIAGNOSE, usage(2000, 200), 700);
        TokenMeter.record(LlmStage.REVIEW, TokenUsage.MISSING, 300);
        tally.add(TokenMeter.end());

        assertEquals(2, tally.tasks());
        assertEquals(3300, tally.totalTokens());
        assertFalse(tally.isEmpty());

        Map<String, Object> m = tally.toMap();
        assertEquals(2, m.get("tasks"));
        assertEquals(3, m.get("calls"));
        // 逐项轨迹(累加值容易算错, 把算式写下来): AF-a = 1000/100 @500ms;
        // AF-b = 2000/200 @700ms 再加一次 MISSING @300ms。
        // 输入 1000+2000+0=3000, 输出 100+200+0=300, 合计 1100+2200+0=3300,
        // 净耗时 500+(700+300)=1500 —— 缺 usage 的那次仍然耗了时间, 必须计入净耗时
        assertEquals(3000L, m.get("promptTokens"));
        assertEquals(300L, m.get("completionTokens"));
        assertEquals(3300L, m.get("totalTokens"));
        assertEquals(1500L, m.get("llmElapsedMs"));
        assertEquals(1, m.get("missingUsage"), "轮级摘要必须暴露 usage 缺失, 否则数字偏低无人知晓");

        String d = tally.describe();
        assertTrue(d.contains("2 个任务"), d);
        assertTrue(d.contains("3 次调用"), d);
        assertTrue(d.contains("无 usage 字段"), d);
    }

    @Test
    void tallyOmitsMissingUsageWhenAllPresent() {
        TokenMeter.Tally tally = new TokenMeter.Tally();
        TokenMeter.begin("AF-ok");
        TokenMeter.record(LlmStage.DIAGNOSE, usage(10, 1), 5);
        tally.add(TokenMeter.end());

        assertFalse(tally.toMap().containsKey("missingUsage"),
                "全部计量正常时不该多一个 0 值字段, /run/now 的响应要保持干净");
        assertFalse(tally.describe().contains("无 usage"), tally.describe());
    }
}
