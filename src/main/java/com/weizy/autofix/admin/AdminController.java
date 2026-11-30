package com.weizy.autofix.admin;

import com.weizy.autofix.config.AutoFixProperties;
import com.weizy.autofix.digest.DigestService;
import com.weizy.autofix.exempt.ExemptScope;
import com.weizy.autofix.exempt.ExemptionStore;
import com.weizy.autofix.gitops.GitCommand;
import com.weizy.autofix.ledger.FixRecordStore;
import com.weizy.autofix.ledger.FixRecordStore.FixRecord;
import com.weizy.autofix.ledger.FixRecordStore.PatchInfo;
import com.weizy.autofix.ledger.PatternCaseStore;
import com.weizy.autofix.ledger.ResolveStatus;
import com.weizy.autofix.llm.LlmDiagnosis;
import com.weizy.autofix.mcp.LingluMcpClient;
import com.weizy.autofix.patch.WorktreeContext;
import com.weizy.autofix.patch.WorktreeManager;
import com.weizy.autofix.replay.PatchReplayService;
import com.weizy.autofix.replay.RecheckService;
import com.weizy.autofix.report.ReportWriter;
import com.weizy.autofix.review.ReviewPipeline;
import com.weizy.autofix.review.RoundResult;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * 管理接口: 标状态、加/停豁免、查台账、手动发日报。
 *
 * **全部无鉴权**, 且 2026-11-16 实测发现可达范围比原先记的大得多:
 * application.yml 只配了 server.port 没配 server.address, 所以实际监听
 * `*:18090`(所有网卡, lsof 证据: TCP *:18090 LISTEN), 内网任意机器都能直接调
 * (curl http://本机内网IP:18090/admin/ledger → 200)。
 *
 * 这里此前写着"全部是无鉴权的本机接口(服务只监听 localhost)"——那是**未经核实的
 * 错误陈述**。含 patch-deliver(能往公司仓库推分支建 MR)、exemptions(能改豁免规则)、
 * ledger(全量台账) 在内的端点一直是内网可达的。当前没出事只是因为"没人知道地址",
 * 而不是"访问不到"——两者安全性完全不同。
 *
 * 因此卡片上仍只印本机命令(不印"群内回复"这种收不到的指令); 而要开放给团队或对外,
 * 必须先做两件事 —— 加鉴权、显式绑定 server.address, 再谈部署位置。
 */
@Slf4j
@RestController
@RequestMapping("/admin")
@RequiredArgsConstructor
public class AdminController {

    /** 允许人工设置的状态; RECURRED/SILENT 是机器判定, 手工设没有意义 */
    private static final List<ResolveStatus> SETTABLE = List.of(
            ResolveStatus.OPEN, ResolveStatus.FIXING, ResolveStatus.RESOLVED,
            ResolveStatus.IGNORED, ResolveStatus.WONTFIX, ResolveStatus.EXEMPTED);

    private final FixRecordStore ledger;
    private final ExemptionStore exemptions;
    private final DigestService digest;
    private final AutoFixProperties props;
    private final WorktreeManager worktrees;
    private final ReviewPipeline reviewPipeline;
    private final PatternCaseStore cases;
    private final ReportWriter reportWriter;
    private final PatchReplayService replayService;
    private final RecheckService recheckService;
    private final LingluMcpClient mcp;

    /**
     * 标记某个工单的解决状态。
     *
     * 状态解析必须**严格**: ResolveStatus.parse() 对未知值回落 OPEN(那是为脏数据设计的),
     * 用在这里的话, `?to=RESOLVE` 这种拼写错误会静默把问题打回 OPEN —— 用户以为标了已解决,
     * 实际系统认为它还没修, 于是继续按退避重推, 而这个人完全不知道自己标错了。
     */
    @PostMapping("/{afNo}/status")
    public Map<String, Object> markStatus(@PathVariable String afNo,
                                          @RequestParam(name = "to") String to,
                                          @RequestParam(name = "note", required = false) String note) {
        ResolveStatus target;
        try {
            target = ResolveStatus.valueOf(to.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException | NullPointerException ex) {
            return error("未知状态: " + to, "可选值", SETTABLE.toString());
        }
        if (!SETTABLE.contains(target)) {
            return error(target + " 由系统自动判定, 不能手工设置", "可选值", SETTABLE.toString());
        }
        Optional<FixRecord> rec = ledger.byAfNo(afNo);
        if (rec.isEmpty()) {
            return error("找不到工单 " + afNo, "提示", "先 GET /admin/ledger 看看有哪些");
        }
        boolean ok = ledger.markStatus(rec.get().fingerprint(), target,
                blankTo(note, "人工标记(" + target + ")"));
        log.info("工单 {} 状态 -> {} (note={})", afNo, target, note);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("afNo", afNo);
        out.put("fingerprint", rec.get().fingerprint());
        out.put("marked", ok);
        out.put("status", target.name());
        out.put("note", blankTo(note, "人工标记(" + target + ")"));
        if (target == ResolveStatus.EXEMPTED) {
            // 只标状态压不住: 状态绑在指纹上, 同一个历史方法换个异常类型就是新指纹, 会重新刷屏。
            // 提示改用 /admin/{afNo}/exempt, 它会顺手沉淀一条跨发版有效的 LOCATION 规则。
            out.put("hint", "建议改用 POST /admin/" + afNo + "/exempt?reason=... "
                    + "—— 它会额外沉淀一条 LOCATION 规则, 换异常类型也不会复发");
        }
        return out;
    }

    /**
     * 标记豁免, 并自动沉淀一条 LOCATION 规则(类全名#方法)。
     *
     * 为什么要沉淀规则而不是只改状态: 状态绑在**指纹**上, 而同一个历史方法
     * 换个异常类型(NullPointer 变 IllegalState)、或发版后抛出点移动, 就是一个新指纹,
     * 会重新刷屏。LOCATION 规则不含行号、不限异常类型, 才能真正压住"这个功能不治理"。
     *
     * @param sink 是否沉淀 LOCATION 规则(默认 true)。规则比状态宽, 想只压当前指纹就传 false
     */
    @PostMapping("/{afNo}/exempt")
    public Map<String, Object> exempt(@PathVariable String afNo,
                                      @RequestParam(name = "reason", required = false) String reason,
                                      @RequestParam(name = "sink", defaultValue = "true") boolean sink) {
        Optional<FixRecord> rec = ledger.byAfNo(afNo);
        if (rec.isEmpty()) {
            return error("找不到工单 " + afNo, "提示", "先 GET /admin/ledger 看看有哪些");
        }
        FixRecord r = rec.get();
        String why = blankTo(reason, "历史功能不可动(人工标记 " + afNo + ")");
        boolean marked = ledger.markStatus(r.fingerprint(), ResolveStatus.EXEMPTED, why);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("afNo", afNo);
        out.put("fingerprint", r.fingerprint());
        out.put("anchorKey", r.anchorKey());
        out.put("marked", marked);
        out.put("reason", why);
        if (sink) {
            Optional<ExemptionStore.Rule> rule = exemptions.sinkLocation(r.anchorKey(), why);
            out.put("sunkRule", rule.map(ExemptionStore.Rule::label).orElse(null));
            if (rule.isEmpty()) {
                out.put("sinkHint", "该工单没有锚点键(状态标记之前的老数据), 请手动加规则: "
                        + "POST /admin/exemptions?scope=LOCATION&pattern=类全名%23方法&reason=...");
            }
        }
        log.info("工单 {} 已豁免, 沉淀规则={}", afNo, out.get("sunkRule"));
        return out;
    }

    /** 新增豁免规则(source=MANUAL)。reason 建议必填 —— 半年后没人记得为什么加, 就无法判断该不该删 */
    @PostMapping("/exemptions")
    public Map<String, Object> addExemption(@RequestParam(name = "scope") String scope,
                                            @RequestParam(name = "pattern") String pattern,
                                            @RequestParam(name = "reason", required = false) String reason) {
        ExemptScope s = ExemptScope.parse(scope);
        if (s == null) {
            return error("未知粒度: " + scope, "可选值", Arrays.toString(ExemptScope.values()));
        }
        if (pattern == null || pattern.isBlank()) {
            return error("pattern 不能为空", "示例", "LOCATION: Foo#bar 或 com.x.*#create*");
        }
        Optional<ExemptionStore.Rule> rule = exemptions.add(s, pattern, reason, "MANUAL");
        if (rule.isEmpty()) {
            return error("规则写入失败", "排查", "看服务日志里的 '豁免规则新增失败'");
        }
        log.info("新增豁免规则 {}", rule.get().label());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("added", true);
        out.put("rule", describe(rule.get()));
        if (reason == null || reason.isBlank()) {
            out.put("warn", "未填写 reason, 已记为占位文本。豁免规则最容易变成永久黑洞, 建议补上原因");
        }
        return out;
    }

    /** 停用规则(软删除: 保留 reason 与命中历史, 才能回答"当初为什么加、吞了多少") */
    @PostMapping("/exemptions/{id}/disable")
    public Map<String, Object> disableExemption(@PathVariable long id) {
        return setEnabled(id, false);
    }

    @PostMapping("/exemptions/{id}/enable")
    public Map<String, Object> enableExemption(@PathVariable long id) {
        return setEnabled(id, true);
    }

    private Map<String, Object> setEnabled(long id, boolean enabled) {
        boolean ok = exemptions.setEnabled(id, enabled);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", id);
        out.put("enabled", enabled);
        out.put("updated", ok);
        if (!ok) {
            out.put("error", "规则 #" + id + " 不存在");
        }
        return out;
    }

    /**
     * 标为刻意豁免: 该规则的命中量不再计入"豁免占比超阈值"告警。
     *
     * 存在的理由: 支付/退款这类团队已决议不治理的链路天然吞掉大部分事件,
     * 算进占比会让告警每轮都红(实测 100%), 红久了就没人看。标了之后告警只盯未背书的规则。
     *
     * **不会降低豁免本身的可观测性**: hit_count 照旧累计, 日报照旧逐条列出并标(刻意)。
     *
     * 注意: 在 application.yml 里声明了 expected 的 CONFIG 规则, 重启会按配置对齐回去
     * (团队级策略以版本库为准); 本接口适用于改 MANUAL/SINK 规则。
     */
    @PostMapping("/exemptions/{id}/expected")
    public Map<String, Object> markExpected(@PathVariable long id) {
        return setExpected(id, true);
    }

    /** 取消刻意豁免标记: 该规则重新计入告警占比(默认态) */
    @PostMapping("/exemptions/{id}/unexpected")
    public Map<String, Object> unmarkExpected(@PathVariable long id) {
        return setExpected(id, false);
    }

    private Map<String, Object> setExpected(long id, boolean expected) {
        boolean ok = exemptions.setExpected(id, expected);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", id);
        out.put("expected", expected);
        out.put("updated", ok);
        if (!ok) {
            out.put("error", "规则 #" + id + " 不存在");
        } else {
            // 回显生效后的占比口径: 改这个标记的唯一目的就是让告警不再恒红,
            // 不回显就得等到下一轮日志才知道到底生效了没
            out.put("totalHits", exemptions.totalHits());
            out.put("unexpectedHits", exemptions.unexpectedHits());
        }
        return out;
    }

    /** 全部豁免规则(含停用), 命中多的靠前 */
    @GetMapping("/exemptions")
    public Map<String, Object> listExemptions() {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (ExemptionStore.Rule r : exemptions.list()) {
            rows.add(describe(r));
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("totalHits", exemptions.totalHits());
        // 告警算的是这个数: 与 totalHits 并列回显, 才能看出有多少量已被人背书
        out.put("unexpectedHits", exemptions.unexpectedHits());
        out.put("count", rows.size());
        out.put("rules", rows);
        return out;
    }

    /**
     * linglu MCP 接入状态。
     *
     * 存在的理由: 令牌配错 / 白名单写错 / linglu 不可达这三种情况在诊断链路里都表现为
     * "静默降级"(那是刻意设计——MCP 不可用不该阻断诊断), 于是从外部完全看不出到底
     * 接没接上。这个端点是唯一的可观测入口。
     *
     * 安全: **绝不回显令牌值**, 只报有无与长度。本接口无鉴权(服务只监听 localhost),
     * 回显值等于把令牌摊给任何能看到响应的人。
     *
     * @param live true(默认)时真实调一次 tools/list 验证可达; false 只看配置不发请求
     */
    @GetMapping("/mcp/status")
    public Map<String, Object> mcpStatus(@RequestParam(name = "live", required = false,
            defaultValue = "true") boolean live) {
        AutoFixProperties.Mcp c = props.getMcp();
        String token = c.getToken();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("enabled", c.isEnabled());
        out.put("tokenPresent", token != null && !token.isBlank());
        out.put("tokenLength", token == null ? 0 : token.strip().length());
        out.put("usable", c.usable());
        out.put("url", c.getBaseUrl() + c.getEndpoint());
        out.put("requestTimeoutSeconds", c.getRequestTimeoutSeconds());
        out.put("allowedTools", c.getAllowedTools());
        out.put("circuitOpen", mcp.circuitOpen());
        // 子开关与全部参数都必须暴露: 2026-11-16 用启动参数临时关掉 request-context 做对照
        // 实验时, status 里看不到它, 只能靠"日志有没有反查行"间接推断——而"没反查日志"
        // 既可能是开关关了, 也可能是本轮就没有带 logId 的错误, 两者分不开。
        // 另一个理由: request-context 的配置值恰好与 Java 默认值全相等, 如果 YAML 键名写错
        // 导致绑定静默失败, 行为上看不出任何差别 —— 把生效值回显出来才能证伪。
        AutoFixProperties.Mcp.RequestContext rc = c.getRequestContext();
        Map<String, Object> rcc = new LinkedHashMap<>();
        rcc.put("enabled", rc.isEnabled());
        rcc.put("windowBeforeSeconds", rc.getWindowBeforeSeconds());
        rcc.put("windowAfterSeconds", rc.getWindowAfterSeconds());
        rcc.put("maxLines", rc.getMaxLines());
        rcc.put("timelineMaxLines", rc.getTimelineMaxLines());
        rcc.put("timelineLineMaxChars", rc.getTimelineLineMaxChars());
        rcc.put("paramMaxChars", rc.getParamMaxChars());
        out.put("requestContext", rcc);
        out.put("requestContextActive", rc.isEnabled() && mcp.enabled());
        out.put("live", live);
        if (!live) {
            return out;
        }
        Optional<List<String>> tools = mcp.listToolNames();
        out.put("reachable", tools.isPresent());
        tools.ifPresent(names -> {
            out.put("serverToolCount", names.size());
            out.put("serverTools", names);
            List<String> blocked = new ArrayList<>();
            for (String n : names) {
                if (!c.toolAllowed(n)) {
                    blocked.add(n);
                }
            }
            out.put("blockedTools", blocked);
            List<String> absent = new ArrayList<>();
            for (String a : c.getAllowedTools()) {
                if (a != null && !a.isBlank() && !names.contains(a.trim())) {
                    absent.add(a.trim());
                }
            }
            // 白名单里写了、服务端却没有的工具 = 配置把名字写错了。这种错静默失效最难查,
            // 所以显式报出来, 而不是只在调用时返回 empty
            out.put("allowedButAbsentOnServer", absent);
        });
        return out;
    }

    /**
     * 真实调一次 sls_search, 验证"令牌有效"之外的另一半: SLS 数据权限。
     *
     * 为何有了 mcp/status 还需要它: status 的 live 探测走 tools/list, 只能证明令牌
     * 过得了鉴权; 而 sls_search 还要过 linglu 侧的 SLS 权限与 logstore 范围。
     * "令牌有效但查不到日志"在诊断链路里同样表现为静默降级, 所以需要一个能当场
     * 区分两者的入口。
     *
     * 返回体刻意带上原始文本(截断): 排查时要看到 linglu 到底回了什么,
     * 而不是只知道"成功/失败"。注意文本可能含生产业务数据(订单号等),
     * 本接口无鉴权、仅监听 localhost, 不要把它暴露到外网。
     */
    @PostMapping("/mcp/probe")
    public Map<String, Object> mcpProbe(
            @RequestParam(name = "logstore", required = false) String logstore,
            @RequestParam(name = "query", required = false, defaultValue = "\" ERROR \"") String query,
            @RequestParam(name = "from", required = false, defaultValue = "-2h") String from,
            @RequestParam(name = "to", required = false) String to,
            @RequestParam(name = "line", required = false, defaultValue = "2") int line,
            @RequestParam(name = "oldest-first", required = false, defaultValue = "false") boolean oldestFirst,
            @RequestParam(name = "full", required = false, defaultValue = "false") boolean full) {
        // logstore 缺省用拉取配置里的第一个: 那肯定是真正在用的服务, 比写死一个强
        String ls = (logstore == null || logstore.isBlank())
                ? props.getSls().getLogstores().split(",")[0].trim()
                : logstore.trim();
        long t0 = System.currentTimeMillis();
        Optional<String> r = mcp.slsSearch(new LingluMcpClient.SlsQuery(ls, query, from, to, line,
                oldestFirst, full));
        long cost = System.currentTimeMillis() - t0;

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("tool", "sls_search");
        out.put("logstore", ls);
        out.put("query", query);
        out.put("window", from + " ~ " + (to == null || to.isBlank() ? "now" : to));
        // 这两个参数回显很必要: 反查同请求上下文时 oldest-first 传错会只拿到 [end] 行,
        // 看上去像"搜不到 [begin]", 实际是被返回窗口切掉了(2026-11-16 实际踩过)
        out.put("line", line);
        out.put("oldestFirst", oldestFirst);
        out.put("full", full);
        out.put("ok", r.isPresent());
        out.put("elapsedMs", cost);
        out.put("circuitOpen", mcp.circuitOpen());
        String text = r.orElse("");
        out.put("chars", text.length());
        out.put("text", text.length() > 3000 ? text.substring(0, 3000) + "…(已截断)" : text);
        if (!r.isPresent()) {
            out.put("hint", "降级为空。依次怀疑: 令牌过期/失效 → 时间窗未覆盖 → logstore 名写错"
                    + "(linglu 写错时会返回完整列表) → query 语法。详见服务日志的 [mcp] 行");
        }
        return out;
    }

    /** 台账当前快照(每指纹一行)。status 可过滤, 逗号分隔多个 */
    @GetMapping("/ledger")
    public Map<String, Object> ledgerList(@RequestParam(name = "status", required = false) String status) {
        List<FixRecord> snapshot = ledger.currentSnapshot();
        List<Map<String, Object>> rows = new ArrayList<>();
        for (FixRecord r : snapshot) {
            if (!statusMatches(r.status(), status)) {
                continue;
            }
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("afNo", r.afNo());
            m.put("service", r.service());
            m.put("env", r.env());
            m.put("exception", r.exception());
            m.put("location", r.location());
            m.put("anchorKey", r.anchorKey());
            m.put("fingerprint", r.fingerprint());
            m.put("status", r.status().name());
            m.put("pushStatus", r.pushStatus());
            m.put("hitCount", r.hitCount());
            m.put("pushCount", r.pushCount());
            m.put("firstSeen", r.firstSeen());
            m.put("lastSeen", r.lastSeen());
            m.put("confidence", r.confidence());
            m.put("note", r.note());
            m.put("reportPath", r.reportPath());
            rows.add(m);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("filter", status);
        out.put("count", rows.size());
        out.put("stats", ledger.stats());
        out.put("records", rows);
        return out;
    }

    /** 全局统计(误报率/治理率的口径都写在这里的返回值上, 不另开接口) */
    @GetMapping("/stats")
    public FixRecordStore.Stats stats() {
        return ledger.stats();
    }

    /** 立即推送日报 */
    @PostMapping("/digest")
    public Map<String, Object> sendDigest() {
        return digest.send();
    }

    /** 只渲染不推送: 调格式时用它, 免得每改一次就往群里发一张 */
    @GetMapping("/digest/preview")
    public Map<String, Object> previewDigest() {
        String card = digest.preview();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("chars", card.length());
        out.put("card", card);
        return out;
    }

    // ==================== V2.2 补丁链路管理 ====================

    /** 工单详情(台账全字段 + 补丁链路执行信息): 补丁卡片/报告的排查入口 */
    @GetMapping("/{afNo}")
    public Map<String, Object> detail(@PathVariable String afNo) {
        Optional<FixRecord> rec = ledger.byAfNo(afNo);
        if (rec.isEmpty()) {
            return error("找不到工单 " + afNo, "提示", "先 GET /admin/ledger 看看有哪些");
        }
        FixRecord r = rec.get();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("afNo", r.afNo());
        m.put("service", r.service());
        m.put("env", r.env());
        m.put("exception", r.exception());
        m.put("location", r.location());
        m.put("anchorKey", r.anchorKey());
        m.put("fingerprint", r.fingerprint());
        m.put("status", r.status().name());
        m.put("pushStatus", r.pushStatus());
        m.put("hitCount", r.hitCount());
        m.put("pushCount", r.pushCount());
        m.put("firstSeen", r.firstSeen());
        m.put("lastSeen", r.lastSeen());
        m.put("rootCause", r.rootCause());
        m.put("confidence", r.confidence());
        m.put("note", r.note());
        m.put("reportPath", r.reportPath());
        m.put("tier", ledger.tierOf(afNo).orElse(null));
        m.put("patch", ledger.patchInfo(afNo).orElse(null));
        return m;
    }

    /**
     * 人工触发单轮 gate 重验: 对 worktree 里存留的补丁重跑一次 gate 链。
     *
     * 适用 gate 规则升级后复查存量补丁、或环境恢复(依赖装好了/测试能跑了)后
     * 想再试一次的工单。前提是 full 模式工单(worktree 存活, fix 分支提交在里面);
     * dry-run 工单的 worktree 已清理, 无从重验。
     */
    @PostMapping("/{afNo}/review")
    public Map<String, Object> rerunReview(@PathVariable String afNo) {
        Optional<FixRecord> rec = ledger.byAfNo(afNo);
        if (rec.isEmpty()) {
            return error("找不到工单 " + afNo, "提示", "先 GET /admin/ledger 看看有哪些");
        }
        FixRecord r = rec.get();
        Optional<PatchInfo> pi = ledger.patchInfo(afNo);
        if (pi.isEmpty() || !pi.get().patchAttempted()) {
            return error("该工单未跑过补丁链路", "提示", "patch.mode 未开启或该工单未进链路");
        }
        String repoPathStr = props.getRepos().get(r.service());
        if (repoPathStr == null) {
            return error("仓库映射缺失: " + r.service(), "提示", "在 application.yml autofix.repos 补映射");
        }
        Path repoPath = Path.of(repoPathStr);
        // worktree 路径带随机 runId(并发隔离), 拼不出来只能前缀反查; 见 WorktreeManager.findExisting
        Optional<Path> found = worktrees.findExisting(r.service(), afNo, repoPath);
        if (found.isEmpty()) {
            return error("worktree 不存在(仅 full 模式成功路径保留)", "提示",
                    "dry-run/失败路径已清理; 要继续修走 POST /admin/" + afNo + "/escalate?note=...");
        }
        Path worktree = found.get();
        // fix 分支单提交: HEAD~1..HEAD 就是补丁全文(gate 靠它定位涉及文件与测试类)
        GitCommand.Out diff = GitCommand.run(worktree, 30, "diff", "HEAD~1", "HEAD");
        String patchText = diff.ok() ? diff.stdout() : null;
        if (patchText == null || patchText.isBlank()) {
            return error("无法从 fix 分支提取补丁(git diff HEAD~1 HEAD 失败)", "stderr",
                    diff.stderr() == null ? "" : diff.stderr());
        }
        // 诊断对象不可完整恢复(台账只存了置信度); 单轮验证不做 confidence 终判,
        // 只为 WorktreeContext 结构完整而恢复, 判定权在看到 gate 结果的人
        LlmDiagnosis d = new LlmDiagnosis();
        d.setRootCause("(人工触发单轮重验, 原始诊断见报告)");
        d.setConfidence(r.confidence());
        // lineVerified 传 false: 台账不存这个字段, 而 verifyOnce 只跑单轮 gate、不做 PASSED 终判
        // (判定权在看到 gate 结果的人), 所以拿不到真值也不影响本接口语义; 但绝不能猜 true——
        // 猜 true 等于给一条没有行号证据的补丁发了客观闸的通行证
        WorktreeContext ctx = new WorktreeContext(afNo, r.service(), repoPath, worktree, patchText, d, false);
        RoundResult result = reviewPipeline.verifyOnce(ctx);
        // 报告追加(可回放纪律): 重验结论必须留痕在工单报告里
        StringBuilder sb = new StringBuilder("\n## 人工重验(gate 单轮)\n\n- 结果: ")
                .append(result.anyRedline() ? "REDLINE"
                        // 环境故障必须与"补丁有失败"分开说, 否则人又去查补丁
                        : result.anyInfra() ? "INFRA_FAILED(审查环境故障, 补丁质量未得到判定)"
                        : result.allPassed() ? "全绿" : "有失败").append('\n');
        result.results().forEach((name, g) -> sb.append("- ").append(name)
                .append(' ').append(RoundResult.symbol(g)).append(": ")
                .append(String.join("; ", g.findings())).append('\n'));
        reportWriter.appendSection(afNo, false, sb.toString());
        log.info("工单 {} 人工重验: {}", afNo, result.summary());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("afNo", afNo);
        out.put("branch", pi.get().branchName());
        out.put("allPassed", result.allPassed());
        out.put("anyRedline", result.anyRedline());
        out.put("anyInfra", result.anyInfra());
        out.put("summary", result.summary());
        out.put("findings", result.allFindings());
        // infra 单独给提示: 这时该修的是工具链, 拿去 escalate 只会把环境问题当补丁问题追
        out.put("hint", result.anyInfra()
                ? "审查判据失效(环境故障), 补丁未被否定: 先修工具链再重验, 不要按补丁失败处理"
                : result.allPassed() && !result.anyRedline()
                        ? "gate 全绿。是否合入 MR 由人判断(诊断置信度 " + r.confidence() + ")"
                        : "仍有失败。继续修走 POST /admin/" + afNo + "/escalate?note=...");
        return out;
    }

    /**
     * T3 存量工单补丁回放: 按台账重建现场重跑「上下文 -> 诊断 -> 补丁链路」, **强制 dry-run**。
     *
     * 与 /{afNo}/review 的区别: review 是对已存留补丁重跑 gate(要 worktree 还活着),
     * 回放是从零重跑整条链路(包含 LLM 诊断), 因此 dry-run 工单也能回放。
     *
     * 四条边界(实现在 PatchReplayService, 测试钉在 PatchReplayServiceTest):
     * 不推卡片、不进 pattern_case、不写台账 patch 列、结果只写独立报告
     * (底稿 reports/dryrun/{afNo}.md + 快照 reports/replay/{afNo}-{时间}.md)。
     *
     * 同步分钟级接口(LLM 诊断 + worktree 编译/单测 gate), 单飞: 上一条未结束时返回 BUSY。
     */
    @PostMapping("/{afNo}/patch-replay")
    public Map<String, Object> patchReplay(@PathVariable String afNo) {
        PatchReplayService.ReplayResult r = replayService.replay(afNo);
        log.info("工单 {} 补丁回放: {} ({})", afNo, r.outcome(), r.hydration());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("afNo", r.afNo());
        out.put("service", r.service());
        out.put("outcome", r.outcome());
        out.put("attempted", r.patchAttempted());
        if (r.error() != null) {
            out.put("error", r.error());
        }
        if (r.note() != null) {
            out.put("note", r.note());
        }
        if (r.radius() != null) {
            out.put("radius", r.radius());
            out.put("reviewRounds", r.reviewRounds());
        }
        out.put("confidence", r.confidence());
        out.put("patternKey", r.patternKey());
        out.put("hydration", r.hydration());
        out.put("hydrationDetail", r.hydrationDetail());
        out.put("reportPath", r.reportPath());
        out.put("snapshotPath", r.snapshotPath());
        out.put("elapsedMs", r.elapsedMs());
        out.put("boundary", "强制 dry-run: 未推卡片/未建分支/未提 MR/未写台账 patch 列/未记 pattern_case");
        return out;
    }

    /**
     * 豁免工单定向复查: 对指定历史工单重新扫描最近日志 + 当前代码, 判断是否已被别人修复。
     *
     * 与 patch-replay 的区别: replay 重放历史证据并试补丁, 不拉新日志;
     * 本端点按 window 重扫目标服务日志, 只给"是否仍在/是否已修"的结论与建议。
     * 边界: 不写台账、不改状态、不停用豁免规则、不推卡片、不建分支、不提 MR。
     *
     * @param afNos    逗号分隔工单号, 单次最多 5 条
     * @param window   时间窗, 形如 7d/24h/30m, 默认 7d, 上限 30d
     * @param diagnose true(默认)额外调 LLM 做当前代码判定; false 只给日志扫描结论(零 token)
     */
    @PostMapping("/recheck")
    public Map<String, Object> recheck(@RequestParam(name = "afNos") String afNos,
                                       @RequestParam(name = "window", defaultValue = "7d") String window,
                                       @RequestParam(name = "diagnose", defaultValue = "true") boolean diagnose) {
        List<String> ids = Arrays.stream(afNos.split(","))
                .map(String::trim).filter(s -> !s.isEmpty()).distinct().toList();
        RecheckService.RecheckBatch batch = recheckService.recheck(ids, window, diagnose);
        log.info("定向复查: outcome={} window={} count={} diagnose={}",
                batch.outcome(), window, batch.count(), diagnose);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("outcome", batch.outcome());
        out.put("window", batch.window());
        out.put("count", batch.count());
        out.put("diagnose", diagnose);
        out.put("boundary", batch.boundary());
        if (batch.error() != null) {
            out.put("error", batch.error());
        }
        out.put("results", batch.results());
        return out;
    }

    /**
     * 人工触发一条存量工单走**真实**补丁链路。与 patch-replay 的唯一区别: 不强制 dry-run。
     *
     * 为什么需要它: 建分支/push/提 MR 这一段**结构上无法用回放验证**(回放把 pipelineDryRun
     * 硬编码成 true), 而自然触发又要等一条新的合格工单自己冒出来。两者叠加的后果是
     * "第一次真实 push" 变成不可控的偶发事件, 而它偏偏是整条链路里唯一不可逆的一步。
     * 本端点把它变成一次可挑工单、可挑时机的受控执行。
     *
     * 安全边界(详见 PatchReplayService 类注释的 DELIVER 段):
     * - **是否真碰远端仍由 patch.mode 决定**; mode=dry-run 时本端点同样停在审查之后,
     *   配置始终是唯一权威, 本端点不绕过它;
     * - 准入必须过 include-services 白名单(回放通道才刻意跳过);
     * - 会写台账 patch 列、会记 pattern_case——因为它就是一次真实交付, 不是验证;
     * - 不推**诊断**卡片(那是"发现新问题"的语义, 人工触发不该刷屏);
     *   但若真在远端产生了 MR/分支, PatchFlow 会推一张**交付**卡片——那是待人办事项,
     *   不推就等于让 MR 静默烂掉(没人知道要合, 也没人知道合完要回填台账);
     * - 覆盖 reports/{afNo}.md 前会先备份到 reports/backup/(那份文件同时是回放的证据来源)。
     *
     * @param confirm 必须原样回传 afNo。误触的代价是一个真实分支 + 一个真实 MR,
     *                所以要求把工单号再打一遍, 而不是一个 ?force=true 就能过
     */
    @PostMapping("/{afNo}/patch-deliver")
    public Map<String, Object> patchDeliver(@PathVariable String afNo,
                                           @RequestParam(name = "confirm", required = false) String confirm) {
        if (confirm == null || !confirm.equals(afNo)) {
            return error("缺少确认参数: 本端点在 patch.mode=full 下会真的建分支、推远端、提 MR",
                    "用法", "POST /admin/" + afNo + "/patch-deliver?confirm=" + afNo);
        }
        String mode = props.getPatch().getMode();
        PatchReplayService.ReplayResult r = replayService.deliver(afNo);
        log.info("工单 {} 人工触发交付(mode={}): {} ({})", afNo, mode, r.outcome(), r.hydration());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("afNo", r.afNo());
        out.put("service", r.service());
        out.put("patchMode", mode);
        out.put("outcome", r.outcome());
        out.put("attempted", r.patchAttempted());
        if (r.error() != null) {
            out.put("error", r.error());
        }
        if (r.note() != null) {
            out.put("note", r.note());
        }
        if (r.radius() != null) {
            out.put("radius", r.radius());
            out.put("reviewRounds", r.reviewRounds());
        }
        if (r.branchName() != null) {
            out.put("branchName", r.branchName());
        }
        if (r.mrUrl() != null) {
            out.put("mrUrl", r.mrUrl());
        }
        out.put("confidence", r.confidence());
        out.put("hydration", r.hydration());
        out.put("reportPath", r.reportPath());
        out.put("snapshotPath", r.snapshotPath());
        out.put("elapsedMs", r.elapsedMs());
        out.put("boundary", props.getPatch().full()
                ? "真实交付: 未推诊断卡片; 已写台账 patch 列(pattern_case 仅在有模式命中时记录);"
                        + " 若已产生 MR/分支, PatchFlow 会另推一张交付卡片;"
                        + " 合并动作需人工在平台执行, 完成后 POST /admin/" + afNo + "/merged?by=<名字> 闭环台账"
                : "patch.mode=" + mode + ", 仍停在审查之后: 未建分支未提 MR、无交付卡片(要真交付先把 mode 配成 full)");
        return out;
    }

    /**
     * 标记修复已部署到生产(人确认后调用): 写入 deployed_at, 之后由既有 SILENT→RESOLVED 自动闭环。
     * 与 /status?to=RESOLVED 的区别: deployed 只确认"代码上了生产", 不直接判"问题已修好"——
     * 好不好由后续日志观测决定(72h 无复现→SILENT→7天→RESOLVED)。
     */
    @PostMapping("/{afNo}/deployed")
    public Map<String, Object> deployed(@PathVariable String afNo) {
        Optional<FixRecord> rec = ledger.byAfNo(afNo);
        if (rec.isEmpty()) {
            return error("找不到工单 " + afNo, "提示", "先 GET /admin/ledger 看看有哪些");
        }
        boolean ok = ledger.markDeployed(afNo);
        log.info("工单 {} 标记已部署生产", afNo);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("afNo", afNo);
        out.put("deployed", ok);
        out.put("status", rec.get().status().name());
        out.put("hint", "已进入生产观测期: 72h 无复现→SILENT→7天→RESOLVED 自动闭环");
        return out;
    }

    /** 上线待发布清单: 有 fix 分支/MR 但尚未部署生产的工单(按服务分组, 供流水线选分支) */
    @GetMapping("/pending-release")
    public Map<String, Object> pendingRelease() {
        List<FixRecordStore.PendingProduction> items = ledger.pendingProduction();
        Map<String, List<Map<String, Object>>> byService = new LinkedHashMap<>();
        for (FixRecordStore.PendingProduction p : items) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("afNo", p.afNo());
            m.put("branch", p.branchName());
            m.put("mr", p.mrUrl());
            m.put("mrCreated", p.mrCreated());
            m.put("status", p.resolveStatus());
            m.put("waitingSince", p.updatedAt());
            byService.computeIfAbsent(p.service(), k -> new ArrayList<>()).add(m);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("count", items.size());
        out.put("services", byService);
        out.put("hint", "按 service 分组; 在流水线选对应 fix 分支发布生产; 部署后 POST /admin/{afNo}/deployed 进入观测期");
        return out;
    }

    /**
     * 标记 MR 已人工合入(V2.2 闭环终点): 台账记 merged_by + 工单标 RESOLVED。
     * 合入人必须可追溯——回滚追责与 V2.3 免审准入的人工合入率统计都要用。
     */
    @PostMapping("/{afNo}/merged")
    public Map<String, Object> merged(@PathVariable String afNo,
                                      @RequestParam(name = "by") String by) {
        if (by == null || by.isBlank()) {
            return error("by 必填", "说明", "合入人要可追溯(回滚追责/免审准入统计的数据源)");
        }
        Optional<FixRecord> rec = ledger.byAfNo(afNo);
        if (rec.isEmpty()) {
            return error("找不到工单 " + afNo, "提示", "先 GET /admin/ledger 看看有哪些");
        }
        boolean mergedOk = ledger.markMerged(afNo, by.trim());
        boolean statusOk = ledger.markStatus(rec.get().fingerprint(), ResolveStatus.RESOLVED,
                "自动修复 MR 已合入(合入人: " + by.trim() + ")");
        log.info("工单 {} 标记合入(by={})", afNo, by);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("afNo", afNo);
        out.put("mergedBy", by.trim());
        out.put("ledgerMarked", mergedOk);
        out.put("statusResolved", statusOk);
        return out;
    }

    /**
     * 降级人工(V2.2): REVIEW_FAILED/ABORTED 的工单, 人决定接手自己修。
     * note 必填——降级原因必须可追溯, 否则半年后无法回答"这条为什么没走自动修复"。
     */
    @PostMapping("/{afNo}/escalate")
    public Map<String, Object> escalate(@PathVariable String afNo,
                                        @RequestParam(name = "note") String note) {
        if (note == null || note.isBlank()) {
            return error("note 必填", "说明", "降级原因必须可追溯(方案 V2.2); 例: 修订空转, 根因涉及契约变更");
        }
        Optional<FixRecord> rec = ledger.byAfNo(afNo);
        if (rec.isEmpty()) {
            return error("找不到工单 " + afNo, "提示", "先 GET /admin/ledger 看看有哪些");
        }
        boolean ok = ledger.markStatus(rec.get().fingerprint(), ResolveStatus.FIXING, "人工接手: " + note.trim());
        log.info("工单 {} 降级人工: {}", afNo, note);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("afNo", afNo);
        out.put("fingerprint", rec.get().fingerprint());
        out.put("marked", ok);
        out.put("status", "FIXING");
        out.put("note", note.trim());
        return out;
    }

    /**
     * 标记回滚(V2.2): 自动修复 MR 被 revert 后的闭环动作, 一步做三件事:
     * 台账 reverted=1(挂 revert-of 链) + 案例转 ROLLED_BACK(成熟度回滚率+1)
     * + 状态回 OPEN(问题仍在, 退避到期重新提醒人工修)。
     *
     * revert-of: 若本次回滚连带 revert 了另一条自动修复, 填那个 af_no,
     * 防"回滚动作再触发新工单"形成自动修复死循环。
     */
    @PostMapping("/{afNo}/reverted")
    public Map<String, Object> reverted(@PathVariable String afNo,
                                        @RequestParam(name = "note", required = false) String note,
                                        @RequestParam(name = "revert-of", required = false) String revertOf) {
        Optional<FixRecord> rec = ledger.byAfNo(afNo);
        if (rec.isEmpty()) {
            return error("找不到工单 " + afNo, "提示", "先 GET /admin/ledger 看看有哪些");
        }
        boolean ledgerOk = ledger.markReverted(afNo, revertOf);
        boolean caseOk = cases.markRolledBack(afNo);
        boolean statusOk = ledger.markStatus(rec.get().fingerprint(), ResolveStatus.OPEN,
                "自动修复被回滚" + (note == null || note.isBlank() ? "" : ": " + note.trim()));
        log.info("工单 {} 标记回滚(案例 ROLLED_BACK={}, 状态回 OPEN={})", afNo, caseOk, statusOk);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("afNo", afNo);
        out.put("ledgerMarked", ledgerOk);
        out.put("caseMarked", caseOk);
        out.put("statusReopened", statusOk);
        if (revertOf != null && !revertOf.isBlank()) {
            out.put("revertOf", revertOf.trim());
        }
        return out;
    }

    /** 模式成熟度(案例数/回滚率): V2.3 免审准入的数据源, 日报成熟度分节的同口径 */
    @GetMapping("/pattern-stats")
    public Map<String, Object> patternStats() {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (PatternCaseStore.CaseStat s : cases.statsAll()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("patternKey", s.patternKey());
            m.put("total", s.total());
            m.put("rolledBack", s.rolled());
            m.put("rollbackRate", String.format(Locale.ROOT, "%.0f%%", s.rollbackRate() * 100));
            rows.add(m);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("count", rows.size());
        out.put("patterns", rows);
        return out;
    }

    private boolean statusMatches(ResolveStatus actual, String filter) {
        if (filter == null || filter.isBlank()) {
            return true;
        }
        for (String part : filter.split(",")) {
            if (actual.name().equalsIgnoreCase(part.trim())) {
                return true;
            }
        }
        return false;
    }

    private Map<String, Object> describe(ExemptionStore.Rule r) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", r.id());
        m.put("scope", r.scope() == null ? "(非法)" : r.scope().name());
        m.put("pattern", r.pattern());
        m.put("reason", r.reason());
        m.put("source", r.source());
        m.put("enabled", r.enabled());
        m.put("expected", r.expected());
        m.put("hitCount", r.hitCount());
        m.put("lastHitAt", r.lastHitAt());
        return m;
    }

    private Map<String, Object> error(String msg, String hintKey, String hint) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("error", msg);
        m.put(hintKey, hint);
        return m;
    }

    private static String blankTo(String s, String fallback) {
        return s == null || s.isBlank() ? fallback : s.trim();
    }
}

