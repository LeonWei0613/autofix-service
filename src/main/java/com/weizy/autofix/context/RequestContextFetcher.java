package com.weizy.autofix.context;

import com.weizy.autofix.config.AutoFixProperties;
import com.weizy.autofix.mcp.LingluMcpClient;
import com.weizy.autofix.signal.ErrorEvent;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 按 logId 反查同一次请求的上下文(诊断输入增强)。
 *
 * 要解决的问题: ERROR 行只有异常与堆栈, 没有触发它的入参, 而根因常在入参里。
 * AF-20261109-335 的真因是客户端传了空 orderId, 但系统只看到 NumberFormatException,
 * 于是把补丁修在 patientAge 的解析处——症状消了, 根因还在, 换个入口照样复现;
 * 而四 gate 全绿也没拦住, 因为闸门验的是"补丁是否符合诊断", 不是"诊断是否符合事实"。
 *
 * 决定性证据(RequestFilter 的 [begin] 行, 含 requestUri + requestParam)与 ERROR
 * **同 logId 但不是同一行**, SlsErrorPuller 只取 ERROR 那一行, 所以系统从来没看过入参。
 *
 * 只对有 logId 的错误生效: 定时任务/MQ 消费/Redis 订阅/异步线程池的 ERROR 无 logId
 * (见 SlsErrorPuller 的 query 注释), 那些场景直接跳过, 行为与接入前完全一致。
 *
 * 失败策略与 DgateMetaClient / LingluMcpClient 一致: 查不到就返回 empty, 绝不阻断诊断。
 */
@Slf4j
@Component
public class RequestContextFetcher {

    /** linglu 返回的首行: "# project/logstore 窗口 [...] query=... 共 N 条" */
    private static final Pattern TOTAL = Pattern.compile("共\\s*(\\d+)\\s*条");
    /** 原始日志的毫秒时间戳(linglu 自己加的行首前缀只到秒, 故带毫秒的必是原始时间) */
    private static final Pattern TS = Pattern.compile("(\\d{2}:\\d{2}:\\d{2}\\.\\d{3})");
    /** "[RequestFilter.java : 41]" */
    private static final Pattern LOC = Pattern.compile("\\[(\\w+\\.java)\\s*:\\s*(\\d+)\\]");
    private static final Pattern LEVEL = Pattern.compile("\\b(ERROR|WARN|INFO|DEBUG|TRACE)\\b");
    private static final Pattern URI = Pattern.compile("requestUri:([^,\\s]+)");
    private static final Pattern METHOD = Pattern.compile("requestMethod:([A-Za-z]+)");
    /** requestParam 是 [begin] 行的最后一段, 故贪婪取到行尾 */
    private static final Pattern PARAM = Pattern.compile("requestParam:(.*)$");

    private final AutoFixProperties props;
    private final LingluMcpClient mcp;

    public RequestContextFetcher(AutoFixProperties props, LingluMcpClient mcp) {
        this.props = props;
        this.mcp = mcp;
    }

    /** 这一步的开关 = 自身开关 && MCP 通道可用。任一不满足即整块跳过 */
    public boolean enabled() {
        return props.getMcp().getRequestContext().isEnabled() && mcp.enabled();
    }

    /**
     * 反查一条错误所属请求的上下文。
     *
     * @return empty 的情形(全部只记日志): 未启用 / 无 logId / MCP 查不到 / 返回里没有可用行
     */
    public Optional<CodeContext.RequestContext> fetch(ErrorEvent e) {
        if (!enabled() || e == null) {
            return Optional.empty();
        }
        String logId = e.getLogId();
        if (logId == null || logId.isBlank()) {
            // 不是异常, 是常态: 非 HTTP 入口的错误本来就没有 logId
            log.debug("[{}] 该错误无 logId(非 HTTP 入口), 跳过请求上下文反查", e.getLogstore());
            return Optional.empty();
        }
        AutoFixProperties.Mcp.RequestContext c = props.getMcp().getRequestContext();
        long t0 = System.currentTimeMillis();
        // 时间窗以 ERROR 自身时间戳为锚: [begin] 在其之前秒级, [end] 在其之后
        String from = String.valueOf(Math.max(0, e.getTimestamp() - c.getWindowBeforeSeconds()));
        String to = String.valueOf(e.getTimestamp() + c.getWindowAfterSeconds());
        Optional<String> raw = mcp.slsSearch(LingluMcpClient.SlsQuery.timeline(
                e.getLogstore(), logId.trim(), from, to, c.getMaxLines()));
        long cost = System.currentTimeMillis() - t0;
        if (raw.isEmpty()) {
            log.info("[{}] logId={} 请求上下文反查无结果({}ms), 本轮降级为仅 ERROR 行",
                    e.getLogstore(), logId, cost);
            return Optional.empty();
        }
        CodeContext.RequestContext ctx = parse(logId.trim(), raw.get(), cost, c);
        if (ctx == null) {
            log.info("[{}] logId={} 反查返回 {} 字符但未解析出可用行({}ms), 降级",
                    e.getLogstore(), logId, raw.get().length(), cost);
            return Optional.empty();
        }
        log.info("[{}] logId={} 反查到请求上下文: uri={} param={} 时间线{}/{}行 {}ms",
                e.getLogstore(), logId, ctx.getRequestUri(),
                ctx.getRequestParam() == null ? "(未提取到)" : ctx.getRequestParam().length() + "字符",
                ctx.getTimeline().size(), ctx.getTotalLines(), cost);
        return Optional.of(ctx);
    }

    /**
     * 解析 linglu 的返回文本。包级可见以便单测直接喂真实样本。
     *
     * @return null 表示没解析出任何可用行(一行日志都没匹配上)
     */
    CodeContext.RequestContext parse(String logId, String text, long elapsedMs,
                                     AutoFixProperties.Mcp.RequestContext c) {
        if (text == null || text.isBlank()) {
            return null;
        }
        int total = 0;
        Matcher tm = TOTAL.matcher(text);
        if (tm.find()) {
            try {
                total = Integer.parseInt(tm.group(1));
            } catch (NumberFormatException ignore) {
                // "共 N 条" 解析不出来不影响主体, 只是 totalLines 显示为 0
            }
        }

        List<RawLine> lines = new ArrayList<>();
        String uri = null;
        String method = null;
        String param = null;
        for (String ln : text.split("\n")) {
            if (ln.startsWith("#") || ln.isBlank()) {
                continue;
            }
            RawLine rl = RawLine.of(ln, c.getTimelineLineMaxChars());
            if (rl == null) {
                continue;
            }
            lines.add(rl);
            // [begin] 行是入参的唯一来源, 且一次请求只有一条。
            // 必须从 **未截断的原文** 提取: [begin] 行自带 53 字符的 logId 前缀,
            // 整行常超 timelineLineMaxChars(160), 先截断再提取会把 requestParam 的尾部切掉
            // (实测切在 {"orderId":["20261109122 处)——而那个尾部恰恰可能是根因。
            if (param == null && rl.begin) {
                if (uri == null) {
                    uri = group(URI, rl.fullMessage);
                }
                if (method == null) {
                    method = group(METHOD, rl.fullMessage);
                }
                String p = group(PARAM, rl.fullMessage);
                // 空串也要留: "入参是空的"本身就是根因, 与"没提取到"必须区分开
                param = p == null ? null : truncate(p, c.getParamMaxChars());
            }
        }
        if (lines.isEmpty()) {
            return null;
        }
        List<String> timeline = selectTimeline(lines, c.getTimelineMaxLines());
        return CodeContext.RequestContext.builder()
                .logId(logId)
                .requestUri(uri)
                .requestMethod(method)
                .requestParam(param)
                .timeline(timeline)
                .totalLines(total > 0 ? total : lines.size())
                .truncated(timeline.size() < lines.size())
                .elapsedMs(elapsedMs)
                .build();
    }

    /**
     * 时间线裁剪: 行数超预算时按优先级保留, 但**输出必须维持时间正序**
     * (时间线的价值就在于顺序, 乱序等于没有)。
     *
     * 优先级: 首行([begin], 入参所在) 与 末行([end], 含耗时) > ERROR/WARN 行 > 其余按时间顺序补齐。
     * 之所以把首尾钉死: 一次请求的边界信息(入参 / 总耗时)最不可替代, 而中间行多是过程日志。
     */
    List<String> selectTimeline(List<RawLine> lines, int maxLines) {
        int total = lines.size();
        int limit = Math.max(1, maxLines);
        TreeSet<Integer> keep = new TreeSet<>();
        if (total <= limit) {
            for (int i = 0; i < total; i++) {
                keep.add(i);
            }
        } else {
            keep.add(0);
            keep.add(total - 1);
            for (int i = 0; i < total && keep.size() < limit; i++) {
                if (lines.get(i).errorish) {
                    keep.add(i);
                }
            }
            // 关键行不满预算时, 从头按序补齐: [begin] 之后紧接着的几行往往就是出错的那次调用
            for (int i = 1; i < total - 1 && keep.size() < limit; i++) {
                keep.add(i);
            }
            // ERROR/WARN 太多导致超预算: 保首行, 其余按重要性截断(首尾优先已在上面保证)
            while (keep.size() > limit) {
                Integer last = keep.last();
                if (last != null && last != total - 1) {
                    keep.remove(last);
                } else {
                    keep.remove(keep.first());
                }
            }
        }
        List<String> out = new ArrayList<>(keep.size());
        for (int i : keep) {
            out.add(lines.get(i).render());
        }
        return out;
    }

    private static String group(Pattern p, String s) {
        Matcher m = p.matcher(s);
        return m.find() ? m.group(1).trim() : null;
    }

    private static String truncate(String s, int max) {
        if (s == null) {
            return null;
        }
        return s.length() <= max ? s : s.substring(0, max) + "…(入参已截断)";
    }

    /** 一行原始日志解析后的最小结构 */
    static final class RawLine {
        final String time;
        final String location;
        final String level;
        /** 截断后的消息, 仅用于时间线渲染(控制 prompt 预算) */
        final String message;
        /** 未截断的完整消息, 用于提取 requestUri/requestParam 等字段 */
        final String fullMessage;
        final boolean errorish;
        final boolean begin;

        private RawLine(String time, String location, String level, String message, String fullMessage) {
            this.time = time;
            this.location = location;
            this.level = level;
            this.message = message;
            this.fullMessage = fullMessage;
            this.errorish = "ERROR".equals(level) || "WARN".equals(level);
            this.begin = fullMessage.contains("[begin]");
        }

        /**
         * 宽松解析: 时间/位置/级别任一缺失也尽量保留该行(用 "?" 占位), 只有整行连时间都
         * 匹配不上才丢弃。宁可行内字段不全, 也不要因为格式微差把整条证据丢掉。
         */
        static RawLine of(String line, int msgMaxChars) {
            Matcher ts = TS.matcher(line);
            if (!ts.find()) {
                return null;
            }
            String time = ts.group(1);
            Matcher loc = LOC.matcher(line);
            String location = loc.find() ? loc.group(1) + ":" + loc.group(2) : "?";
            Matcher lv = LEVEL.matcher(line);
            String level = lv.find() ? lv.group(1) : "?";
            // 消息取 " - " 之后; 没有该分隔符时退回整行(去掉时间前缀), 保证不丢内容
            int sep = line.indexOf(" - ");
            String full = (sep > 0 ? line.substring(sep + 3) : line.substring(Math.min(line.length(), ts.end()))).strip();
            String msg = full.length() > msgMaxChars ? full.substring(0, msgMaxChars) + "…" : full;
            return new RawLine(time, location, level, msg, full);
        }

        /** 时间线渲染: [begin] 行的入参已单独成字段, 这里只留标记避免整段重复占预算 */
        String render() {
            if (begin) {
                return time + " " + location + " " + level + " [begin] 请求入站(入参见 requestParam 字段)";
            }
            return time + " " + location + " " + level + " " + message;
        }
    }
}
