package com.weizy.autofix.signal;

import com.aliyun.openservices.log.Client;
import com.aliyun.openservices.log.common.LogContent;
import com.aliyun.openservices.log.common.LogItem;
import com.aliyun.openservices.log.common.QueriedLog;
import com.aliyun.openservices.log.exception.LogException;
import com.aliyun.openservices.log.request.GetLogsRequest;
import com.weizy.autofix.config.AutoFixProperties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * SLS ERROR 日志拉取 + 单条日志文本解析。
 *
 * 只读操作。时间窗游标存 workdir/state.json, 全部处理成功后才推进游标。
 */
@Slf4j
@Component
public class SlsErrorPuller {

    private static final Pattern HEAD_LINE = Pattern.compile(
            "^(\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}\\.\\d{3}) \\[([^\\]]+)\\] (\\w+) (\\S+) \\[([^\\]:]+)\\s*:\\s*(\\d+)\\] - (.*)$");
    private static final Pattern LOG_ID = Pattern.compile("logId[:：]\\s*([0-9A-Za-z._-]+_[0-9a-fA-F-]+)");
    // 注意: 不能用 \b 做边界, logId 形如 172.16.1.249_35c32... 中下划线是 word 字符, \b 会失配
    private static final Pattern IPV4 = Pattern.compile("(?<![\\d.])(\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}\\.\\d{1,3})(?![\\d.])");
    private static final Pattern EXCEPTION_LINE = Pattern.compile("^([\\w.$]+(?:Exception|Error|Throwable))\\s*:\\s*(.*)$");
    private static final Pattern AT_FRAME = Pattern.compile("^\\s*at\\s+(\\S+)\\(([\\w$]+\\.java:\\d+)\\)");
    private static final Pattern SQL_START = Pattern.compile("^###\\s*SQL\\s*:\\s*(.*)$");

    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    /** 只保留该级别: query " ERROR " 是全文匹配, 会命中含 error 字样的 WARN/INFO */
    private static final String LEVEL_ERROR = "ERROR";

    private final AutoFixProperties props;
    private final List<Client> clients = new ArrayList<>();

    public SlsErrorPuller(AutoFixProperties props) {
        this.props = props;
    }

    /** 调试: 同窗口多个 query 变体的命中数对比, 定位 query 语法问题 */
    public java.util.Map<String, Object> probeQueries(long fromSec, long toSec) {
        java.util.Map<String, Object> out = new java.util.LinkedHashMap<>();
        String logstore = props.getSls().getLogstores().split(",")[0].trim();
        // 1) 先列 project 下全部 logstore, 与预期清单对比(验证 region/project 指向)
        try {
            var lsResp = client().ListLogStores(props.getSls().getProject(), 0, 100);
            java.util.List<String> names = new java.util.ArrayList<>();
            for (int i = 0; i < lsResp.GetCount(); i++) {
                names.add(lsResp.GetLogStores().get(i));
            }
            out.put("_logstores", names);
        } catch (Exception ex) {
            out.put("_logstores", "ERR: " + ex.getMessage());
        }
        // 2) 对照: 活跃 logstore(appserver) 同窗口全量计数
        try {
            GetLogsRequest req0 = new GetLogsRequest(props.getSls().getProject(), "appserver",
                    (int) fromSec, (int) toSec, "", "*", 1, 0, true);
            var resp0 = client().GetLogs(req0);
            out.put("_appstore_count", resp0.GetAllHeaders().getOrDefault("x-log-count", "?"));
        } catch (Exception ex) {
            out.put("_appstore_count", "ERR: " + ex.getMessage());
        }
        // 3) GetHistograms 判别: 分桶计数 vs GetLogs 条数, 区分 API 行差异
        try {
            var hResp = client().GetHistograms(props.getSls().getProject(), logstore,
                    (int) fromSec, (int) toSec, "", "*");
            long total = 0;
            for (var h : hResp.GetHistograms()) {
                total += h.GetCount();
            }
            out.put("_histogram_total", total);
        } catch (Exception ex) {
            out.put("_histogram_total", "ERR: " + ex.getMessage());
        }
        String[] variants = {"*", "ERROR", "\" ERROR \"", "logId", "\" ERROR \" logId"};
        for (String q : variants) {
            try {
                GetLogsRequest req = new GetLogsRequest(props.getSls().getProject(), logstore,
                        (int) fromSec, (int) toSec, "", q, 10, 0, true);
                var resp = client().GetLogs(req);
                out.put(q, resp.getLogs() == null ? 0 : resp.getLogs().size());
                if ("*".equals(q)) {
                    // 服务端真实命中数与响应格式(排查 SDK 解析层)
                    out.put("_headers", resp.GetAllHeaders());
                }
                if ("*".equals(q)) {
                    // forward 对照实验: 验证多shard场景下 forward 的作用
                    try {
                        GetLogsRequest reqF = new GetLogsRequest(props.getSls().getProject(), logstore,
                                (int) fromSec, (int) toSec, "", "*", 10, 0, true);
                        reqF.SetForward(true);
                        var respF = client().GetLogs(reqF);
                        out.put("_star_forward_true", respF.getLogs() == null ? 0 : respF.getLogs().size());
                    } catch (Exception ex) {
                        out.put("_star_forward_true", "ERR: " + ex.getMessage());
                    }
                }
                if ("*".equals(q)) {
                    // 参数组合矩阵: 6参简版 / reverse=false / line=100
                    try {
                        var resp6 = client().GetLogs(props.getSls().getProject(), logstore,
                                (int) fromSec, (int) toSec, "", "*");
                        out.put("_star_simple6", resp6.getLogs() == null ? 0 : resp6.getLogs().size());
                    } catch (Exception ex) {
                        out.put("_star_simple6", "ERR: " + ex.getMessage());
                    }
                    try {
                        GetLogsRequest reqR = new GetLogsRequest(props.getSls().getProject(), logstore,
                                (int) fromSec, (int) toSec, "", "*", 100, 0, false);
                        var respR = client().GetLogs(reqR);
                        out.put("_star_reverse_false", respR.getLogs() == null ? 0 : respR.getLogs().size());
                    } catch (Exception ex) {
                        out.put("_star_reverse_false", "ERR: " + ex.getMessage());
                    }
                }
            } catch (Exception ex) {
                out.put(q, "ERR: " + ex.getMessage());
            }
        }
        out.put("_window", format(fromSec) + " ~ " + format(toSec));
        out.put("_logstore", logstore);
        return out;
    }

    private synchronized Client client() {
        if (clients.isEmpty()) {
            clients.add(new Client(props.getSls().getEndpoint(),
                    props.getSls().getAccessKeyId(), props.getSls().getAccessKeySecret()));
        }
        return clients.get(0);
    }

    /**
     * 拉取一个时间窗内全部 logstore 的 ERROR 事件并解析。
     */
    public List<ErrorEvent> pull(long fromSec, long toSec) throws LogException {
        List<ErrorEvent> events = new ArrayList<>();
        for (String logstore : props.getSls().getLogstores().split(",")) {
            String ls = logstore.trim();
            if (ls.isEmpty()) {
                continue;
            }
            events.addAll(pullLogstore(ls, fromSec, toSec));
        }
        log.info("SLS 拉取完成 [{} ~ {}], 共 {} 条 ERROR 事件", format(fromSec), format(toSec), events.size());
        return events;
    }

    /**
     * 拉取单个 logstore 的 ERROR 事件。
     * public: 豁免工单定向复查(RecheckService)只扫目标工单所属服务, 不全量拉所有 logstore。
     */
    public List<ErrorEvent> pullLogstore(String logstore, long fromSec, long toSec) throws LogException {
        List<ErrorEvent> events = new ArrayList<>();
        // 分页拉取
        int offset = 0;
        int line = 100;
        while (true) {
            // 陷阱: 9参构造实际参数序为 (.., offset, line, reverse) 与直觉相反,
            // 构造后用 setter 显式赋值, 杜绝 line=0 导致恒空的问题
            GetLogsRequest req = new GetLogsRequest(
                    props.getSls().getProject(), logstore,
                    (int) fromSec, (int) toSec,
                    "", props.getSls().getQuery(), 0, line, true);
            req.SetOffset(offset);
            req.SetLine(line);
            req.SetReverse(true);
            // 多shard logstore: forward=false 只查部分shard会恒空, 必须开forward
            req.SetForward(true);
            List<QueriedLog> logs = client().GetLogs(req).getLogs();
            if (logs == null || logs.isEmpty()) {
                break;
            }
            for (QueriedLog q : logs) {
                LogItem item = q.GetLogItem();
                if (item == null) {
                    continue;
                }
                ErrorEvent e = parse(logstore, extractContent(item), item.GetTime(), q.GetSource());
                if (e != null) {
                    events.add(e);
                }
            }
            if (logs.size() < line) {
                break;
            }
            offset += line;
        }
        return events;
    }

    /**
     * 解析一条多行日志为结构化事件, 非 ERROR 级别或无堆栈的返回 null。
     *
     * public: 除拉取链路外, T3 补丁回放也用它——回放从工单报告的「错误证据」块
     * 取回原始日志文本后走同一套解析, 业务帧/异常消息/SQL 的提取口径不能分叉
     * (分叉一次, 回放的诊断输入就与生产不是同一个东西, 回放结论也就不能代表生产)。
     *
     * @param source SLS __source__(采集端机器 IP), 环境判定的权威来源
     */
    public ErrorEvent parse(String logstore, String content, long timeSec, String source) {
        if (content == null || content.isBlank()) {
            return null;
        }
        String[] lines = content.split("\n", -1);
        // 首行可能带行首空白
        Matcher head = HEAD_LINE.matcher(lines[0].trim());
        if (!head.matches()) {
            // 无法解析首行格式(非标准 pattern 日志), 跳过
            return null;
        }
        // query " ERROR " 为全文匹配, 会命中正文含 error 字样的 WARN/INFO
        // (如 Dubbo "error code: 1-37"、ZooKeeper "unknown error"), 按级别字段二次校验
        if (!LEVEL_ERROR.equalsIgnoreCase(head.group(3))) {
            return null;
        }

        ErrorEvent.ErrorEventBuilder b = ErrorEvent.builder()
                .logstore(logstore)
                .raw(content)
                .timestamp(timeSec)
                .timeText(format(timeSec))
                .level(head.group(3))
                .thread(head.group(2))
                .logger(head.group(4))
                .file(head.group(5).trim())
                .line(Integer.parseInt(head.group(6)))
                .message(head.group(7));

        List<String> stack = new ArrayList<>();
        List<String> bizFrames = new ArrayList<>();
        StringBuilder sql = new StringBuilder();
        boolean inSql = false;
        String exceptionType = null;
        String exceptionMsg = null;

        for (int i = 1; i < lines.length; i++) {
            String ln = lines[i];
            String trimmed = ln.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            // MyBatis SQL 段
            Matcher sqlM = SQL_START.matcher(trimmed);
            if (sqlM.matches()) {
                inSql = true;
                sql.setLength(0);
                sql.append(sqlM.group(1).trim()).append(' ');
                continue;
            }
            if (inSql) {
                if (trimmed.startsWith("###")) {
                    inSql = false;
                } else {
                    sql.append(trimmed).append(' ');
                    continue;
                }
            }
            // Caused by 行
            String eff = trimmed.startsWith("Caused by:") ? trimmed.substring(10).trim() : trimmed;
            Matcher exM = EXCEPTION_LINE.matcher(eff);
            if (exM.matches() && exceptionType == null) {
                exceptionType = exM.group(1);
                exceptionMsg = exM.group(2);
                continue;
            }
            // at 帧
            Matcher atM = AT_FRAME.matcher(trimmed);
            if (atM.matches()) {
                stack.add(trimmed);
                String frame = atM.group(1);
                String fileLine = atM.group(2);
                if (frame.startsWith("com.xiaoluyy.")) {
                    bizFrames.add(frame + "(" + fileLine + ")");
                }
                continue;
            }
            // 异常消息跨行(如 fastjson 的描述行)或其余内容归入堆栈上下文
            if (exceptionType != null && exceptionMsg != null && exceptionMsg.length() < 200 && !trimmed.startsWith("at ")) {
                exceptionMsg = exceptionMsg + " " + trimmed;
            }
        }

        // 无异常类型且无堆栈: 判定为非异常类 ERROR(纯文本错误), 仍然保留但标记
        if (exceptionType == null && stack.isEmpty()) {
            return null;
        }

        b.exceptionType(exceptionType != null ? exceptionType : "UnknownError")
                .exceptionMsg(truncate(exceptionMsg, 500))
                .stackLines(stack)
                .businessFrames(bizFrames);

        // 机器 IP: 以 SLS __source__ 为权威(不依赖日志正文), 无 logId 的错误
        // (Redis 订阅/MQ 消费/异步线程池/定时任务)同样能定位环境
        if (source != null && !source.isBlank()) {
            b.hostIp(source.trim());
        }
        Matcher logIdM = LOG_ID.matcher(content);
        if (logIdM.find()) {
            String logId = logIdM.group(1);
            b.logId(logId);
            // __source__ 缺失时才回退到 logId 内嵌 IP
            if (source == null || source.isBlank()) {
                Matcher ipM = IPV4.matcher(logId);
                if (ipM.find()) {
                    b.hostIp(ipM.group(1));
                }
            }
        }

        // SQL 规整
        String sqlText = sql.toString().replaceAll("\\s+", " ").trim();
        b.sqlText(sqlText.isEmpty() ? null : sqlText);

        return b.build();
    }

    /** 取日志正文: logtail 整行采集通常在 content/__content__ 字段, 兼容无 key 情况 */
    static String extractContent(LogItem item) {
        if (item.GetLogContents() == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (LogContent c : item.GetLogContents()) {
            String key = c.GetKey();
            if (key == null || key.isBlank() || "content".equals(key) || "__content__".equals(key) || "message".equals(key)) {
                if (sb.length() > 0) {
                    sb.append('\n');
                }
                sb.append(c.GetValue() == null ? "" : c.GetValue());
            }
        }
        return sb.toString();
    }

    public static String truncate(String s, int max) {
        if (s == null) {
            return null;
        }
        return s.length() <= max ? s : s.substring(0, max) + "...(截断)";
    }

    public static String format(long epochSec) {
        return LocalDateTime.ofInstant(Instant.ofEpochSecond(epochSec), ZoneId.systemDefault()).format(TS);
    }
}
