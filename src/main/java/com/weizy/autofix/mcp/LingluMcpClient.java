package com.weizy.autofix.mcp;

import com.weizy.autofix.config.AutoFixProperties;
import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.client.transport.HttpClientStreamableHttpTransport;
import io.modelcontextprotocol.spec.McpSchema;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * linglu MCP 客户端(2026-11-16 接入)。
 *
 * linglu 是公司用了很久的生产工单排查平台, 经 MCP 暴露 14 个工具。本工程要的不是
 * "多一个日志源"(SLS 已用 aliyun-log SDK 直连), 而是能按 logId 反查**同一次请求的
 * 其它日志行**: ERROR 行本身往往不含入参, 而根因常在入参里。AF-20261109-335 就是
 * 把空 orderId 误判成 patientAge 缺失——决定性证据 RequestFilter:41 的 requestParam
 * 与 ERROR 同 logId 但不是同一行, 而 SlsErrorPuller 只取 ERROR 那一行。
 *
 * transport 选型(2026-11-16 实测, 见 application.yml 的 autofix.mcp 段注释):
 * linglu 的 /mcp 是 **streamable HTTP**, 不是老式 SSE——GET + Accept: text/event-stream
 * 会挂住不结束(25s 只收到 45 字节), 故必须用 HttpClientStreamableHttpTransport。
 * 服务端无状态(不下发 Mcp-Session-Id), 但仍按规范走 initialize 以拿到 protocolVersion。
 *
 * 失败策略与 DgateMetaClient 一致: **任何失败均优雅降级**(返回 empty, 不阻断诊断流程)。
 * 额外加了熔断: MCP 是诊断的增强信息源而非必需项, 若 linglu 不可达就让每条工单都白等
 * 一次 90s 超时, 代价远大于收益(本工程被"修订轮烧 1173s"咬过, 对链路延迟敏感)。
 */
@Slf4j
@Component
public class LingluMcpClient {

    /** 连续失败达到此数即本进程内停用; 重启服务可恢复 */
    static final int FAILURE_THRESHOLD = 3;

    private final AutoFixProperties props;
    private final Object initLock = new Object();
    private final AtomicInteger consecutiveFailures = new AtomicInteger();

    /** 惰性初始化: 启动时不连, 免得 linglu 不可达拖慢/阻塞服务启动 */
    private volatile McpSyncClient client;
    private volatile boolean circuitOpen;

    public LingluMcpClient(AutoFixProperties props) {
        this.props = props;
    }

    /** 配置可用(开关开 + 令牌非空)且熔断未打开 */
    public boolean enabled() {
        return props.getMcp().usable() && !circuitOpen;
    }

    /** 熔断是否已打开(可观测用: /admin/mcp/status)。打开后本进程不再尝试连接 */
    public boolean circuitOpen() {
        return circuitOpen;
    }

    /** 白名单判定。空白的 tool 名一律拒绝 */
    public boolean toolAllowed(String tool) {
        return props.getMcp().toolAllowed(tool);
    }

    /**
     * 调用一个工具, 返回其文本内容(多块按顺序拼接)。
     *
     * 降级为 empty 的情形(全部只记日志, 不抛异常):
     * 未启用 / 工具不在白名单 / 连接或调用失败 / 工具自身返回 isError / 返回无文本内容。
     */
    public Optional<String> callTool(String tool, Map<String, Object> args) {
        if (!enabled()) {
            return Optional.empty();
        }
        if (!toolAllowed(tool)) {
            // 白名单外的工具连尝试都不尝试: dws/submit_feedback/dgate_exec_sql 有写副作用,
            // 自动链路里"拒绝"必须是默认结果, 不能依赖调用方自觉
            log.warn("[mcp] 工具 {} 不在白名单 {}, 已拒绝", tool, props.getMcp().getAllowedTools());
            return Optional.empty();
        }
        try {
            McpSyncClient c = client();
            if (c == null) {
                return Optional.empty();
            }
            McpSchema.CallToolResult r = c.callTool(new McpSchema.CallToolRequest(tool, args));
            if (Boolean.TRUE.equals(r.isError())) {
                log.warn("[mcp] 工具 {} 返回 isError=true: {}", tool, brief(text(r)));
                return Optional.empty();
            }
            String text = text(r);
            if (text.isBlank()) {
                log.info("[mcp] 工具 {} 返回空内容, 降级为无 MCP 上下文", tool);
                return Optional.empty();
            }
            consecutiveFailures.set(0);
            return Optional.of(text);
        } catch (Exception ex) {
            onFailure(tool, ex);
            return Optional.empty();
        }
    }

    /**
     * 查生产日志(sls_search 的定型封装)。参数名与 linglu 的 schema 对齐,
     * 调用方不必知道 MCP 细节。
     *
     * @param logstore 服务名, 如 cloudonlineapi(写错 linglu 会返回完整列表)
     * @param query    SLS 查询语句; 多词空格为 AND, 短语精确匹配需自带双引号
     * @param fromTime 起始: unix 秒 / "2026-11-09 00:00:00" / -90m|-2h|-3d
     * @param toTime   结束, 同上; 传 null 用 linglu 默认(now)
     * @param line     返回条数(linglu 上限 500)
     */
    public Optional<String> slsSearch(String logstore, String query, String fromTime, String toTime, int line) {
        if (logstore == null || logstore.isBlank()) {
            return Optional.empty();
        }
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("logstore", logstore.trim());
        if (query != null && !query.isBlank()) {
            args.put("query", query);
        }
        if (fromTime != null && !fromTime.isBlank()) {
            args.put("from_time", fromTime);
        }
        if (toTime != null && !toTime.isBlank()) {
            args.put("to_time", toTime);
        }
        if (line > 0) {
            args.put("line", line);
        }
        return callTool("sls_search", args);
    }

    /** 服务端实际暴露的工具名(健康检查用); 未启用或失败时返回 empty */
    public Optional<List<String>> listToolNames() {
        if (!enabled()) {
            return Optional.empty();
        }
        try {
            McpSyncClient c = client();
            if (c == null) {
                return Optional.empty();
            }
            List<String> names = new ArrayList<>();
            for (McpSchema.Tool t : c.listTools().tools()) {
                names.add(t.name());
            }
            consecutiveFailures.set(0);
            return Optional.of(names);
        } catch (Exception ex) {
            onFailure("tools/list", ex);
            return Optional.empty();
        }
    }

    /** 惰性建连。返回 null 表示建连失败(已记日志/已计失败), 调用方降级 */
    private McpSyncClient client() {
        McpSyncClient c = client;
        if (c != null) {
            return c;
        }
        // 诊断链路可能与 admin 端点(回放/交付)并发, 建连必须串行, 否则会建出多个连接
        synchronized (initLock) {
            if (client != null) {
                return client;
            }
            AutoFixProperties.Mcp m = props.getMcp();
            try {
                HttpClientStreamableHttpTransport transport =
                        HttpClientStreamableHttpTransport.builder(m.getBaseUrl())
                                .endpoint(m.getEndpoint())
                                .customizeRequest(b -> b.header("Authorization", bearer(m.getToken())))
                                .connectTimeout(Duration.ofSeconds(15))
                                .build();
                McpSyncClient built = McpClient.sync(transport)
                        .requestTimeout(Duration.ofSeconds(Math.max(5, m.getRequestTimeoutSeconds())))
                        .initializationTimeout(Duration.ofSeconds(30))
                        .build();
                McpSchema.InitializeResult init = built.initialize();
                client = built;
                log.info("[mcp] 已连接 {}{}: protocolVersion={} server={} 白名单={}",
                        m.getBaseUrl(), m.getEndpoint(), init.protocolVersion(),
                        init.serverInfo() == null ? "?" : init.serverInfo().name(),
                        m.getAllowedTools());
                return built;
            } catch (Exception ex) {
                onFailure("initialize", ex);
                return null;
            }
        }
    }

    private void onFailure(String what, Exception ex) {
        int n = consecutiveFailures.incrementAndGet();
        if (n >= FAILURE_THRESHOLD && !circuitOpen) {
            circuitOpen = true;
            // 只在打开熔断那一刻报 error: 之后每次调用都静默跳过, 否则日志会被同一原因刷满
            log.error("[mcp] 连续 {} 次失败(最近: {} -> {}), 本进程内停用 MCP; "
                    + "诊断降级为仅 ERROR 行, 重启服务可恢复", n, what, ex.getMessage());
            return;
        }
        log.warn("[mcp] {} 失败({}/{}): {}", what, n, FAILURE_THRESHOLD, ex.getMessage());
    }

    /** MCP 结果统一在 content[] 里, 只取文本块; 非文本块降级为其字符串形式 */
    private static String text(McpSchema.CallToolResult r) {
        StringBuilder sb = new StringBuilder();
        for (McpSchema.Content c : r.content() == null ? List.<McpSchema.Content>of() : r.content()) {
            if (c instanceof McpSchema.TextContent tc) {
                sb.append(tc.text() == null ? "" : tc.text());
            } else if (c != null) {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    private static String brief(String s) {
        if (s == null) {
            return "";
        }
        String one = s.replaceAll("\\s+", " ").strip();
        return one.length() > 300 ? one.substring(0, 300) + "…" : one;
    }

    /**
     * 规范化 Authorization 值。配置里存的是纯令牌, 但使用者很可能直接把
     * ~/.qoder/mcp.json 里的 "Bearer llmcp_xxx" 整串复制过来, 不兼容就会拼成
     * "Bearer Bearer xxx" 然后拿到一个看不懂的 401。
     */
    static String bearer(String token) {
        String t = token == null ? "" : token.strip();
        return t.regionMatches(true, 0, "Bearer ", 0, 7) ? t : "Bearer " + t;
    }

    @PreDestroy
    void shutdown() {
        McpSyncClient c = client;
        if (c == null) {
            return;
        }
        try {
            c.closeGracefully();
            log.info("[mcp] 连接已关闭");
        } catch (Exception ex) {
            log.warn("[mcp] 关闭连接异常: {}", ex.getMessage());
        }
    }
}
