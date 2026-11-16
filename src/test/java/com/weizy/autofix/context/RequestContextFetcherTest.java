package com.weizy.autofix.context;

import com.weizy.autofix.config.AutoFixProperties;
import com.weizy.autofix.mcp.LingluMcpClient;
import com.weizy.autofix.signal.ErrorEvent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * RequestContextFetcher 的解析、裁剪与降级行为。
 *
 * 样本取自 2026-11-16 对 linglu sls_search 的**真实返回**(cloudonlineapi,
 * logId=00044-172.16.1.2_af07fd66-…, /doctor/printMedicalRecord), 逐字保留其格式:
 * 行首有 linglu 自己加的秒级 [yyyy-MM-dd HH:mm:ss] 前缀, 其后才是原始日志行。
 * 用手搓的"理想格式"测解析器是常见陷阱——它会通过, 然后在线上遇到真实格式就崩。
 */
class RequestContextFetcherTest {

    private static final String LOG_ID = "00044-172.16.1.2_af07fd66-4f11-4401-93a1-b465a571bcde";

    /** 真实返回的样子: 首行是 linglu 的统计头, 之后每行前置它自己加的时间戳 */
    private static final String SAMPLE = """
            # prod-xiaolu-logback/cloudonlineapi 窗口 [2026-11-09 17:00:00 ~ 2026-11-09 17:20:00] query=%s 共 4 条
            [2026-11-09 17:10:01] 2026-11-09 17:10:01.208 [http-nio-8814-exec-5] INFO  c.x.c.common.filter.RequestFilter [RequestFilter.java : 41] - logId:%s,[begin]requestMethod:GET,requestUri:/doctor/printMedicalRecord,requestParam:{"orderId":["20261109122946786505"]}
            [2026-11-09 17:10:02] 2026-11-09 17:10:02.771 [http-nio-8814-exec-5] INFO  c.x.c.biz.impl.DoctorBizServiceImpl [DoctorBizServiceImpl.java : 1086] - logId:%s,处理病例详情pdf，加载字体
            [2026-11-09 17:10:02] 2026-11-09 17:10:02.840 [http-nio-8814-exec-5] ERROR c.x.c.api.DoctorController [DoctorController.java : 351] - logId:%s,病例详情pdf异常
            [2026-11-09 17:10:02] 2026-11-09 17:10:02.852 [http-nio-8814-exec-5] INFO  c.x.c.common.filter.RequestFilter [RequestFilter.java : 43] - logId:%s,[end]costTime:1644
            """.formatted(LOG_ID, LOG_ID, LOG_ID, LOG_ID, LOG_ID);

    private LingluMcpClient mcp;
    private AutoFixProperties props;
    private RequestContextFetcher fetcher;

    @BeforeEach
    void setUp() {
        mcp = mock(LingluMcpClient.class);
        props = new AutoFixProperties();
        props.getMcp().setEnabled(true);
        props.getMcp().setToken("llmcp_test");
        when(mcp.enabled()).thenReturn(true);
        fetcher = new RequestContextFetcher(props, mcp);
    }

    private static ErrorEvent event(String logId) {
        return ErrorEvent.builder()
                .logstore("cloudonlineapi")
                .timestamp(1762679402L)
                .logId(logId)
                .exceptionType("java.lang.NumberFormatException")
                .build();
    }

    // ---------- 解析 ----------

    @Test
    void parsesUriMethodAndParamFromRealSample() {
        when(mcp.slsSearch(any())).thenReturn(Optional.of(SAMPLE));
        CodeContext.RequestContext rc = fetcher.fetch(event(LOG_ID)).orElseThrow();

        assertEquals(LOG_ID, rc.getLogId());
        assertEquals("GET", rc.getRequestMethod());
        assertEquals("/doctor/printMedicalRecord", rc.getRequestUri());
        assertEquals("{\"orderId\":[\"20261109122946786505\"]}", rc.getRequestParam());
        assertEquals(4, rc.getTotalLines(), "总行数应取 linglu 统计头里的\"共 N 条\"");
        assertEquals(4, rc.getTimeline().size(), "统计头那一行不算日志行");
        assertFalse(rc.isTruncated(), "4 行未超默认上限 15, 不该标节选");
    }

    /**
     * 这条是整个特性的存在理由: AF-20261109-335 的真因是客户端传了空 orderId,
     * 而系统只看到 NumberFormatException。解析必须把那个空串**原样保留**,
     * 任何"空值当成没值"的处理都会让模型重新犯同一个错。
     */
    @Test
    void emptyParamValueIsKeptAsEvidenceNotNull() {
        String blank = SAMPLE.replace("{\"orderId\":[\"20261109122946786505\"]}", "{\"orderId\":[\"\"]}");
        when(mcp.slsSearch(any())).thenReturn(Optional.of(blank));
        CodeContext.RequestContext rc = fetcher.fetch(event(LOG_ID)).orElseThrow();

        assertNotNull(rc.getRequestParam(), "空值入参必须非 null —— 它就是根因");
        assertEquals("{\"orderId\":[\"\"]}", rc.getRequestParam());
    }

    @Test
    void missingBeginLineYieldsNullParamNotNull() {
        // 没有 [begin] 行(比如窗口没覆盖到): param 必须是 null, 让 prompt 明说"未提取到"
        String noBegin = SAMPLE.lines()
                .filter(l -> !l.contains("[begin]"))
                .reduce("", (a, b) -> a + b + "\n");
        when(mcp.slsSearch(any())).thenReturn(Optional.of(noBegin));
        CodeContext.RequestContext rc = fetcher.fetch(event(LOG_ID)).orElseThrow();

        assertNull(rc.getRequestParam(), "\"没提取到\"必须是 null, 不能是空串, 两者语义相反");
        assertNull(rc.getRequestUri());
    }

    /**
     * 回归防护: [begin] 行自带 53 字符 logId 前缀, 整行常超 timelineLineMaxChars(160)。
     * 曾因"先截断消息再提取入参"把 requestParam 尾部切掉(实测切在 {"orderId":["20261109122 处),
     * 而那个尾部恰恰是根因所在。入参只应受 paramMaxChars 限制, 与时间线行长无关。
     */
    @Test
    void longParamIsNotCutByTimelineLineLimit() {
        props.getMcp().getRequestContext().setTimelineLineMaxChars(20);   // 故意压到极小
        when(mcp.slsSearch(any())).thenReturn(Optional.of(SAMPLE));
        CodeContext.RequestContext rc = fetcher.fetch(event(LOG_ID)).orElseThrow();

        assertEquals("{\"orderId\":[\"20261109122946786505\"]}", rc.getRequestParam(),
                "时间线行长限制不得影响入参提取");
        assertEquals("/doctor/printMedicalRecord", rc.getRequestUri(), "URI 同理");
    }

    @Test
    void overlongParamIsTruncatedWithMarker() {
        props.getMcp().getRequestContext().setParamMaxChars(20);
        when(mcp.slsSearch(any())).thenReturn(Optional.of(SAMPLE));
        CodeContext.RequestContext rc = fetcher.fetch(event(LOG_ID)).orElseThrow();

        assertTrue(rc.getRequestParam().endsWith("…(入参已截断)"), "截断必须留痕, 否则模型会把半截 JSON 当完整入参");
        assertTrue(rc.getRequestParam().length() < 40);
    }

    // ---------- 查询参数 ----------

    @Test
    void queriesWithTimelineShapeAndWindowAroundError() {
        when(mcp.slsSearch(any())).thenReturn(Optional.of(SAMPLE));
        fetcher.fetch(event(LOG_ID));

        var captor = org.mockito.ArgumentCaptor.forClass(LingluMcpClient.SlsQuery.class);
        verify(mcp).slsSearch(captor.capture());
        LingluMcpClient.SlsQuery q = captor.getValue();

        assertEquals("cloudonlineapi", q.logstore());
        assertEquals(LOG_ID, q.query(), "query 必须是完整 logId 裸串: 只查 uuid 段 0 命中");
        assertTrue(q.oldestFirst(), "必须时间正序, 否则拿不到最早的 [begin] 行");
        assertTrue(q.full(), "必须不截断, 否则长的 requestParam 会被切掉");
        assertEquals(String.valueOf(1762679402L - 300), q.fromTime(), "窗口应以 ERROR 时间戳为锚往前 300s");
        assertEquals(String.valueOf(1762679402L + 60), q.toTime());
        assertEquals(40, q.line());
    }

    // ---------- 时间线裁剪 ----------

    @Test
    void timelineKeepsFirstLastAndErrorLinesWhenOverBudget() {
        // 4 行样本, 预算 3 → 必须丢一行, 丢的应该是普通 INFO 过程行
        props.getMcp().getRequestContext().setTimelineMaxLines(3);
        when(mcp.slsSearch(any())).thenReturn(Optional.of(SAMPLE));
        CodeContext.RequestContext rc = fetcher.fetch(event(LOG_ID)).orElseThrow();

        List<String> tl = rc.getTimeline();
        assertEquals(3, tl.size());
        assertTrue(rc.isTruncated(), "裁过就必须标 truncated, prompt 会据此声明\"节选\"");
        assertTrue(tl.get(0).contains("[begin]"), "首行(入参所在)必须保住");
        assertTrue(tl.get(tl.size() - 1).contains("[end]"), "末行(耗时)必须保住");
        assertTrue(tl.stream().anyMatch(l -> l.contains("ERROR")), "ERROR 行优先级高于普通过程日志");
        assertFalse(tl.stream().anyMatch(l -> l.contains("加载字体")), "预算不足时普通 INFO 过程行应被丢弃");
    }

    @Test
    void totalLinesFallsBackToParsedCountWhenHeaderMissing() {
        String noHeader = SAMPLE.substring(SAMPLE.indexOf('\n') + 1);
        when(mcp.slsSearch(any())).thenReturn(Optional.of(noHeader));
        CodeContext.RequestContext rc = fetcher.fetch(event(LOG_ID)).orElseThrow();

        assertEquals(4, rc.getTotalLines(), "统计头缺失时应退回实际解析到的行数, 而不是 0"
                + "——否则 prompt 会渲染成\"共 0 行, 下列 4 行\"这种自相矛盾的话");
    }

    @Test
    void timelineStaysInChronologicalOrder() {
        props.getMcp().getRequestContext().setTimelineMaxLines(3);
        when(mcp.slsSearch(any())).thenReturn(Optional.of(SAMPLE));
        List<String> tl = fetcher.fetch(event(LOG_ID)).orElseThrow().getTimeline();

        // 时间线的价值全在顺序上: 裁剪后若乱序, 模型会推出错误的因果链
        List<String> times = new ArrayList<>();
        for (String l : tl) {
            times.add(l.substring(0, 12));
        }
        List<String> sorted = new ArrayList<>(times);
        java.util.Collections.sort(sorted);
        assertEquals(sorted, times, "裁剪后仍须时间正序: " + times);
    }

    @Test
    void beginLineRendersCompactInTimeline() {
        when(mcp.slsSearch(any())).thenReturn(Optional.of(SAMPLE));
        CodeContext.RequestContext rc = fetcher.fetch(event(LOG_ID)).orElseThrow();

        String begin = rc.getTimeline().get(0);
        assertFalse(begin.contains("orderId"),
                "入参已单独成字段, 时间线里不该重复整段(白占 prompt 预算)");
        assertTrue(begin.contains("请求入站"), "但要让人/模型看得出这行是入站行");
    }

    // ---------- 降级 ----------

    @Test
    void skipsWithoutConnectingWhenNoLogId() {
        assertEquals(Optional.empty(), fetcher.fetch(event(null)));
        assertEquals(Optional.empty(), fetcher.fetch(event("  ")));
        verify(mcp, never()).slsSearch(any());
    }

    @Test
    void skipsWhenMcpDisabled() {
        when(mcp.enabled()).thenReturn(false);
        assertEquals(Optional.empty(), fetcher.fetch(event(LOG_ID)));
        verify(mcp, never()).slsSearch(any());
    }

    @Test
    void skipsWhenOwnSwitchOff() {
        // 独立开关的意义: 这一步给每条有 logId 的工单加一次外部调用, 要能单独关掉
        props.getMcp().getRequestContext().setEnabled(false);
        assertTrue(mcp.enabled(), "MCP 通道本身仍可用(人工 probe 排障还要用)");
        assertFalse(fetcher.enabled());
        assertEquals(Optional.empty(), fetcher.fetch(event(LOG_ID)));
        verify(mcp, never()).slsSearch(any());
    }

    @Test
    void degradesWhenMcpReturnsEmpty() {
        when(mcp.slsSearch(any())).thenReturn(Optional.empty());
        assertEquals(Optional.empty(), fetcher.fetch(event(LOG_ID)), "查不到就降级, 绝不阻断诊断");
    }

    @Test
    void degradesWhenNothingParseable() {
        when(mcp.slsSearch(any())).thenReturn(Optional.of("# prod-xiaolu-logback/x 共 0 条\n"));
        assertEquals(Optional.empty(), fetcher.fetch(event(LOG_ID)), "只有统计头没有日志行时应降级");
    }

    @Test
    void toleratesGarbageText() {
        when(mcp.slsSearch(any())).thenReturn(Optional.of("完全不是日志格式的一段文本"));
        assertEquals(Optional.empty(), fetcher.fetch(event(LOG_ID)));
    }

    @Test
    void nullEventIsSafe() {
        assertEquals(Optional.empty(), fetcher.fetch(null));
    }
}
