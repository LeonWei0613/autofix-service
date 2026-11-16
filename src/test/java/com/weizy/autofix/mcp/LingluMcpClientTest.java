package com.weizy.autofix.mcp;

import com.weizy.autofix.config.AutoFixProperties;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * LingluMcpClient 的配置语义与降级/熔断行为。
 *
 * **本测试不含任何真实网络调用**: 需要"连接失败"的用例统一指向 127.0.0.1:1
 * (端口 1 必被拒绝且立即返回), 这样既覆盖了失败路径, 又不依赖 linglu 是否在线——
 * 否则离线环境/CI 下会变成假失败, 而假失败的测试比没有测试更糟(它教会人忽略红灯)。
 *
 * 真实的端到端连通性由 workdir/McpProbe.java 与 /admin/mcp/status 承担(需令牌, 不入单测)。
 */
class LingluMcpClientTest {

    /** 不可达地址: 端口 1 无监听, connect 立即被拒 */
    private static final String UNREACHABLE = "http://127.0.0.1:1";

    private static AutoFixProperties props(boolean enabled, String token, List<String> allowed) {
        AutoFixProperties p = new AutoFixProperties();
        AutoFixProperties.Mcp m = p.getMcp();
        m.setEnabled(enabled);
        m.setToken(token);
        m.setAllowedTools(new ArrayList<>(allowed));
        m.setBaseUrl(UNREACHABLE);
        m.setEndpoint("/mcp");
        // 压到最小: 熔断用例要连试 3 次, 超时大了测试就慢
        m.setRequestTimeoutSeconds(5);
        return p;
    }

    private static AutoFixProperties configured() {
        return props(true, "llmcp_test_token", List.of("sls_search", "search_knowledge"));
    }

    // ---------- enabled / usable ----------

    @Test
    void disabledWhenSwitchOff() {
        LingluMcpClient c = new LingluMcpClient(props(false, "llmcp_x", List.of("sls_search")));
        assertFalse(c.enabled(), "开关关时必须不可用, 即使令牌齐全");
    }

    @Test
    void disabledWhenTokenBlank() {
        assertFalse(new LingluMcpClient(props(true, "", List.of("sls_search"))).enabled());
        assertFalse(new LingluMcpClient(props(true, null, List.of("sls_search"))).enabled());
        assertFalse(new LingluMcpClient(props(true, "   ", List.of("sls_search"))).enabled(),
                "纯空白令牌等同没配, 否则会拼出 'Bearer ' 空值然后拿到看不懂的 401");
    }

    @Test
    void enabledWhenSwitchOnAndTokenPresent() {
        assertTrue(new LingluMcpClient(configured()).enabled());
    }

    // ---------- 工具白名单 ----------

    @Test
    void toolAllowedFollowsWhitelist() {
        LingluMcpClient c = new LingluMcpClient(configured());
        assertTrue(c.toolAllowed("sls_search"));
        assertTrue(c.toolAllowed("search_knowledge"));
        assertFalse(c.toolAllowed("dws"), "有写副作用的工具默认必须在白名单外");
        assertFalse(c.toolAllowed("dgate_exec_sql"));
        assertFalse(c.toolAllowed("submit_feedback"));
    }

    @Test
    void toolAllowedRejectsBlankAndNull() {
        LingluMcpClient c = new LingluMcpClient(configured());
        assertFalse(c.toolAllowed(null));
        assertFalse(c.toolAllowed(""));
        assertFalse(c.toolAllowed("   "));
    }

    @Test
    void toolAllowedToleratesPaddingInConfig() {
        // 逗号分隔的配置很容易带出尾随空格, 不该因此静默失效
        LingluMcpClient c = new LingluMcpClient(props(true, "t", List.of(" sls_search ", "")));
        assertTrue(c.toolAllowed("sls_search"));
    }

    @Test
    void emptyWhitelistAllowsNothing() {
        LingluMcpClient c = new LingluMcpClient(props(true, "t", List.of()));
        assertFalse(c.toolAllowed("sls_search"),
                "白名单为空必须是'一个都不允许', 不能退化成全放开——它是唯一挡住副作用的闸门");
    }

    // ---------- 降级(绝不抛异常打断诊断) ----------

    @Test
    void callToolReturnsEmptyWhenDisabled() {
        LingluMcpClient c = new LingluMcpClient(props(false, "llmcp_x", List.of("sls_search")));
        assertEquals(Optional.empty(), c.callTool("sls_search", Map.of("logstore", "cloudonlineapi")));
    }

    /**
     * 安全关键: 白名单外的工具**连尝试都不尝试**。
     * 用 circuitOpen 作"是否真的发起过连接"的探针——建连失败会累加失败计数,
     * 没建连则计数为 0、熔断保持关闭。
     */
    @Test
    void callToolRefusesNonWhitelistedWithoutConnecting() {
        LingluMcpClient c = new LingluMcpClient(configured());
        for (int i = 0; i < 5; i++) {
            assertEquals(Optional.empty(), c.callTool("dws", Map.of("command", "chat send")));
        }
        assertFalse(c.circuitOpen(),
                "5 次白名单外调用后熔断仍未打开, 证明一次都没有尝试建连");
    }

    @Test
    void callToolDegradesToEmptyOnUnreachableServer() {
        LingluMcpClient c = new LingluMcpClient(configured());
        assertEquals(Optional.empty(), c.callTool("sls_search", Map.of("logstore", "cloudonlineapi")),
                "服务不可达时必须降级为 empty, 不能把异常抛给诊断链路");
    }

    @Test
    void slsSearchRejectsBlankLogstoreWithoutConnecting() {
        LingluMcpClient c = new LingluMcpClient(configured());
        assertEquals(Optional.empty(),
                c.slsSearch(new LingluMcpClient.SlsQuery(null, "*", "-1h", null, 10, false, false)));
        assertEquals(Optional.empty(),
                c.slsSearch(new LingluMcpClient.SlsQuery("  ", "*", "-1h", null, 10, false, false)));
        assertEquals(Optional.empty(), c.slsSearch(null), "null query 对象不能抛 NPE");
        assertFalse(c.circuitOpen(), "logstore 为空时应在参数校验阶段就返回, 不该发起连接");
    }

    /**
     * timeline 工厂必须把 oldestFirst 与 full 同时置 true。
     * 这是 2026-11-16 实测踩出来的: [begin] 行是整条请求最早的一条, 而 linglu 默认最新在前,
     * 不置 oldestFirst 就只能拿到 [end] 那几行, 看上去像"按 logId 搜不到入参";
     * 不置 full 则每行被截 500 字符, 长的 requestParam 会被切掉。
     */
    @Test
    void timelineFactoryEnablesOldestFirstAndFull() {
        LingluMcpClient.SlsQuery q = LingluMcpClient.SlsQuery.timeline(
                "cloudonlineapi", "00044-172.16.1.2_abc", "100", "200", 30);
        assertTrue(q.oldestFirst(), "反查同请求上下文必须时间正序, 否则拿不到最早的 [begin] 行");
        assertTrue(q.full(), "入参不能被截断, 否则恰好丢掉最关键的那一段");
        assertEquals(30, q.line());
        assertEquals("cloudonlineapi", q.logstore());
    }

    // ---------- 熔断 ----------

    @Test
    void circuitOpensAfterConsecutiveFailures() {
        LingluMcpClient c = new LingluMcpClient(configured());
        for (int i = 0; i < LingluMcpClient.FAILURE_THRESHOLD; i++) {
            assertFalse(c.circuitOpen(), "第 " + (i + 1) + " 次失败前熔断不该打开");
            c.callTool("sls_search", Map.of("logstore", "cloudonlineapi"));
        }
        assertTrue(c.circuitOpen(), "连续失败达到阈值后必须熔断");
        assertFalse(c.enabled(), "熔断后 enabled() 必须为 false, 后续调用直接跳过不再等超时");
    }

    @Test
    void listToolNamesDegradesWhenUnreachable() {
        LingluMcpClient c = new LingluMcpClient(configured());
        assertEquals(Optional.empty(), c.listToolNames());
    }

    // ---------- Authorization 规范化 ----------

    @Test
    void bearerAddsPrefixForRawToken() {
        assertEquals("Bearer llmcp_abc", LingluMcpClient.bearer("llmcp_abc"));
    }

    @Test
    void bearerDoesNotDoublePrefix() {
        // ~/.qoder/mcp.json 里的值本身带 "Bearer ", 使用者很可能整串复制过来
        assertEquals("Bearer llmcp_abc", LingluMcpClient.bearer("Bearer llmcp_abc"));
        assertEquals("bearer llmcp_abc", LingluMcpClient.bearer("bearer llmcp_abc"),
                "已带前缀时原样保留, 不改写使用者给的大小写");
    }

    @Test
    void bearerStripsSurroundingWhitespace() {
        assertEquals("Bearer llmcp_abc", LingluMcpClient.bearer("  llmcp_abc\n"));
    }

    @Test
    void bearerHandlesNullAndBlank() {
        assertEquals("Bearer ", LingluMcpClient.bearer(null));
        assertEquals("Bearer ", LingluMcpClient.bearer("   "));
    }
}
