package com.weizy.autofix.replay;

import com.weizy.autofix.config.AutoFixProperties;
import com.weizy.autofix.context.CodeContext;
import com.weizy.autofix.context.CodeContextProvider;
import com.weizy.autofix.ledger.FixRecordStore;
import com.weizy.autofix.ledger.FixRecordStore.FixRecord;
import com.weizy.autofix.llm.LlmClient;
import com.weizy.autofix.llm.RecheckVerdict;
import com.weizy.autofix.llm.TokenMeter;
import com.weizy.autofix.signal.ErrorEvent;
import com.weizy.autofix.signal.FingerprintAggregator;
import com.weizy.autofix.signal.FingerprintAggregator.AggregatedError;
import com.weizy.autofix.signal.SlsErrorPuller;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 豁免工单定向复查: 对指定的历史工单重新扫描最近日志 + 当前代码, 判断"是否已被别人修复"。
 *
 * <h2>与相邻通道的边界</h2>
 * <ul>
 *   <li>{@code /run/now}: 全量拉所有 logstore, 走豁免/退避/状态机, 会写台账推卡片。</li>
 *   <li>{@link PatchReplayService#replay}: 按原工单历史证据重跑诊断与补丁 dry-run, 不拉新日志。</li>
 *   <li>本通道: 只扫目标工单所属 logstore 的指定时间窗, 绕过豁免但**不改豁免规则**,
 *       不写台账、不推卡片、不建分支、不提 MR; 只落独立复查报告与结构化建议。</li>
 * </ul>
 *
 * <h2>为什么不能把"最近无日志"直接当成"已修复"</h2>
 * 低频问题、SLS 保留期、环境网段过滤都可能造成无命中。因此最终结论必须同时看:
 * ① 最近同指纹/同锚点命中数; ② 当前代码切片是否仍能看出原根因。
 * 命中数 > 0 时日志事实优先, 强制 STILL_PRESENT; 无命中且无代码证据时只能给 NO_RECENT_HITS/INSUFFICIENT_EVIDENCE。
 *
 * <h2>安全边界</h2>
 * 默认只读。复查不会自动 markStatus、不会 disable 豁免规则、不会触发 patch-deliver。
 * 是否标 RESOLVED / 转 OPEN / 停用规则, 由人看完报告后走既有管理接口显式执行。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class RecheckService {

    private static final DateTimeFormatter SNAP_TS = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");
    private static final Pattern WINDOW = Pattern.compile("^(\\d+)([dhm])$");
    /** 单次批量上限: 复查会拉 SLS + 可能调 LLM, 不设闸会变成另一条不受控的扫描链路 */
    public static final int MAX_BATCH = 5;
    public static final long MIN_WINDOW_SECONDS = 60L;
    public static final long MAX_WINDOW_SECONDS = 30L * 24 * 3600;
    public static final long DEFAULT_WINDOW_SECONDS = 7L * 24 * 3600;

    private static final String BOUNDARY =
            "定向复查: 只读台账与当前代码; 不写台账、不改工单状态、不停用豁免规则、不推卡片、不建分支、不提 MR";

    private final FixRecordStore ledger;
    private final AutoFixProperties props;
    private final SlsErrorPuller puller;
    private final FingerprintAggregator aggregator;
    private final CodeContextProvider contextProvider;
    private final LlmClient llmClient;
    /** 复用回放的现场重建口径: 报告错误证据块优先, 台账字段合成兜底 */
    private final PatchReplayService replayService;

    /** 单飞闸门: 与回放同理, 分钟级动作并发会烧两份 LLM 额度且日志交错无法归因 */
    private final AtomicBoolean running = new AtomicBoolean(false);

    /**
     * 批量复查入口。
     *
     * @param afNos    工单号列表(调用方负责去重/非空)
     * @param window   时间窗, 形如 7d / 24h / 30m
     * @param diagnose true 时额外调 LLM 做当前代码判定; false 时只给日志扫描结论(零 token)
     */
    public RecheckBatch recheck(List<String> afNos, String window, boolean diagnose) {
        long windowSeconds = parseWindowSeconds(window);
        if (windowSeconds < 0) {
            return RecheckBatch.refused(window, "非法时间窗: " + window + " (支持 1m~30d, 形如 7d/24h/30m)");
        }
        List<String> ids = afNos == null ? List.of() : afNos.stream()
                .filter(s -> s != null && !s.isBlank()).map(String::trim).distinct().toList();
        if (ids.isEmpty()) {
            return RecheckBatch.refused(window, "afNos 不能为空");
        }
        if (ids.size() > MAX_BATCH) {
            return RecheckBatch.refused(window, "单次最多复查 " + MAX_BATCH + " 条, 当前 " + ids.size() + " 条");
        }
        if (!running.compareAndSet(false, true)) {
            return RecheckBatch.busy(window);
        }
        try {
            long to = System.currentTimeMillis() / 1000;
            long from = to - windowSeconds;
            List<RecheckResult> results = new ArrayList<>();
            for (String afNo : ids) {
                results.add(recheckOne(afNo, from, to, window, diagnose));
            }
            log.info("[recheck] 批量复查完成: {} 条 · 窗口 {} · diagnose={}", results.size(), window, diagnose);
            return new RecheckBatch("OK", window, results.size(), results, BOUNDARY, null);
        } finally {
            running.set(false);
        }
    }

    private RecheckResult recheckOne(String afNo, long from, long to, String window, boolean diagnose) {
        Optional<FixRecord> opt = ledger.byAfNo(afNo);
        if (opt.isEmpty()) {
            return errorResult(afNo, null, null, "NOT_FOUND", "台账里没有这条工单");
        }
        FixRecord r = opt.get();
        try {
            // ① 只拉目标服务, 不全量扫所有 logstore
            List<ErrorEvent> events = puller.pullLogstore(r.service(), from, to);
            List<AggregatedError> aggs = aggregator.aggregate(events);
            List<AggregatedError> matches = aggs.stream().filter(a -> matches(a, r)).toList();
            int recentHits = matches.stream().mapToInt(AggregatedError::getCount).sum();
            long recentLastSeen = matches.stream().mapToLong(AggregatedError::getLastSeen).max().orElse(0L);

            // ② 有最近命中就用最近现场; 没有则按历史证据重建, 仍要读当前代码判断根因是否已消除
            AggregatedError agg;
            String evidenceSource;
            if (!matches.isEmpty()) {
                agg = matches.get(0);
                evidenceSource = "RECENT_SLS";
            } else {
                PatchReplayService.Hydration h = replayService.hydrate(r);
                agg = AggregatedError.ofReplay(r.fingerprint(), h.event(), r.hitCount(),
                        r.firstSeen(), r.lastSeen(), r.env());
                evidenceSource = h.source();
            }
            CodeContext ctx = contextProvider.build(agg);
            if (ctx == null) {
                ctx = CodeContext.builder().build();
            }

            // ③ 可选 LLM 判定。TokenMeter 边界必须 finally 清理(调度/HTTP 线程复用)
            RecheckVerdict verdict = null;
            if (diagnose) {
                TokenMeter.begin("recheck-" + afNo);
                try {
                    String prompt = buildPrompt(r, agg, ctx, recentHits, recentLastSeen, window, evidenceSource);
                    verdict = llmClient.recheck(prompt).orElse(null);
                } finally {
                    TokenMeter.end();
                }
            }

            // ④ 日志事实优先: 命中 > 0 强制 STILL_PRESENT, 不允许 LLM 用代码推测覆盖客观命中
            String finalVerdict;
            String action;
            String confidence;
            String reason;
            if (recentHits > 0) {
                finalVerdict = "STILL_PRESENT";
                action = "MANUAL_REVIEW";
                confidence = verdict != null ? verdict.confidenceLabel() : "medium";
                reason = "最近 " + window + " 窗口仍命中 " + recentHits + " 次"
                        + (recentLastSeen > 0 ? ", 最近 " + SlsErrorPuller.format(recentLastSeen) : "")
                        + "。" + (verdict != null && verdict.getReason() != null
                        ? " LLM: " + verdict.getReason() : " 未做 LLM 代码判定。")
                        + " 是否撤销豁免/转人工修复需显式确认。";
            } else if (verdict != null) {
                finalVerdict = verdict.verdictLabel();
                action = verdict.actionLabel();
                confidence = verdict.confidenceLabel();
                reason = "最近 " + window + " 窗口无同指纹/同锚点命中。"
                        + (verdict.getReason() == null ? "" : " LLM: " + verdict.getReason());
            } else {
                finalVerdict = "NO_RECENT_HITS";
                action = "MANUAL_REVIEW";
                confidence = "low";
                reason = "最近 " + window + " 窗口无命中, 且未获得 LLM 代码判定; 不能仅凭无日志认定已修复。";
            }

            Path report = writeReport(afNo, r, window, from, to, recentHits, recentLastSeen,
                    evidenceSource, ctx, verdict, finalVerdict, action, confidence, reason, diagnose);
            log.info("[recheck][{}] {} · 命中 {} · 证据 {} · 建议 {} · 报告 {}",
                    afNo, finalVerdict, recentHits, evidenceSource, action, report);
            return new RecheckResult(afNo, r.service(), r.status().name(), finalVerdict, action,
                    confidence, reason, recentHits, recentLastSeen, evidenceSource, verdict != null,
                    report == null ? null : report.toString(), null);
        } catch (Exception ex) {
            log.error("[recheck][{}] 复查异常: {}", afNo, ex.getMessage(), ex);
            return errorResult(afNo, r.service(), r.status().name(), "ERROR", "复查异常: " + ex.getMessage());
        }
    }

    /** 同指纹精确命中, 或同锚点(类#方法)命中——后者覆盖"异常类型变了但仍是同一历史方法"的情况 */
    static boolean matches(AggregatedError a, FixRecord r) {
        if (a == null || r == null) {
            return false;
        }
        if (a.getFingerprint() != null && a.getFingerprint().equals(r.fingerprint())) {
            return true;
        }
        String anchor = a.anchorKey();
        return anchor != null && anchor.equals(r.anchorKey());
    }

    private String buildPrompt(FixRecord r, AggregatedError agg, CodeContext ctx,
                               int recentHits, long recentLastSeen, String window, String evidenceSource) {
        StringBuilder sb = new StringBuilder();
        sb.append("## 复查任务\n");
        sb.append("判断下面这条历史豁免工单的原根因, 在当前代码与最近日志证据下是否仍然存在。");
        sb.append("不要给出补丁, 不要建议自动改状态或自动撤销豁免。\n\n");

        sb.append("## 原工单\n");
        sb.append("- 工单: ").append(r.afNo()).append(" · 服务: ").append(r.service())
                .append(" · 当前台账状态: ").append(r.status()).append('\n');
        sb.append("- 异常: ").append(r.exception()).append('\n');
        sb.append("- 位置: ").append(r.location()).append(" · 锚点: ").append(r.anchorKey()).append('\n');
        sb.append("- 原根因: ").append(orDash(r.rootCause())).append('\n');
        sb.append("- 原备注: ").append(orDash(r.note())).append('\n');
        sb.append("- 历史累计: ").append(r.hitCount()).append(" 次 · ")
                .append(SlsErrorPuller.format(r.firstSeen())).append(" ~ ")
                .append(SlsErrorPuller.format(r.lastSeen())).append("\n\n");

        sb.append("## 最近日志扫描\n");
        sb.append("- 时间窗: ").append(window).append('\n');
        sb.append("- 同指纹/同锚点命中: ").append(recentHits).append(" 次\n");
        sb.append("- 最近命中时间: ").append(recentLastSeen > 0
                ? SlsErrorPuller.format(recentLastSeen) : "(无)").append('\n');
        sb.append("- 本次代码上下文证据来源: ").append(evidenceSource).append('\n');
        if (recentHits > 0 && agg.getLast() != null) {
            sb.append("- 最近一条错误摘要: ")
                    .append(SlsErrorPuller.truncate(agg.getLast().getExceptionMsg(), 300)).append('\n');
            sb.append("\n```\n").append(SlsErrorPuller.truncate(agg.getLast().getRaw(), 1200)).append("\n```\n");
        }
        sb.append('\n');

        sb.append("## 当前代码上下文\n");
        sb.append("- 仓库: ").append(ctx.getRepoName() == null ? "(未定位)" : ctx.getRepoName()).append('\n');
        sb.append("- 代码版本: ").append(ctx.getGitVersion() == null ? "(未知)" : ctx.getGitVersion())
                .append(ctx.isLineVerified() ? " · 行号已对上" : " · ⚠ 行号未对上, 仅近似").append('\n');
        int budget = Math.max(2000, props.getLlm().getMaxInputChars() - sb.length());
        List<CodeContext.CodeSlice> slices = ctx.getSlices() == null ? List.of() : ctx.getSlices();
        if (slices.isEmpty()) {
            sb.append("(无代码切片: 不能据此判断已修复)\n");
        }
        for (CodeContext.CodeSlice s : slices) {
            String head = "\n### " + s.getClassName() + "#" + s.getMethodName()
                    + " (" + s.getFile() + ":" + s.getStartLine() + ")\n";
            String code = s.getCode() == null ? "" : s.getCode();
            int remain = budget - head.length();
            if (remain <= 200) {
                sb.append("\n(其余切片因预算省略)\n");
                break;
            }
            sb.append(head);
            String body = code.length() > remain ? code.substring(0, remain) + "\n...(截断)" : code;
            sb.append("```java\n").append(body).append("\n```\n");
            budget -= head.length() + body.length() + 16;
        }
        sb.append("\n## 输出要求\n");
        sb.append("只输出 JSON: {\"verdict\":\"...\",\"reason\":\"...\",\"recommended_action\":\"...\",\"confidence\":\"...\"}\n");
        return sb.toString();
    }

    private Path writeReport(String afNo, FixRecord r, String window, long from, long to,
                             int recentHits, long recentLastSeen, String evidenceSource,
                             CodeContext ctx, RecheckVerdict verdict,
                             String finalVerdict, String action, String confidence,
                             String reason, boolean diagnose) {
        try {
            Path dir = Path.of(props.getWorkdir(), "reports", "recheck");
            Files.createDirectories(dir);
            Path file = dir.resolve(afNo + "-" + LocalDateTime.now().format(SNAP_TS) + ".md");
            StringBuilder sb = new StringBuilder();
            sb.append("# ").append(afNo).append(" 豁免复查报告\n\n");
            sb.append("## 复查结论\n\n");
            sb.append("- 判定: **").append(finalVerdict).append("**\n");
            sb.append("- 建议动作: ").append(action).append(" (仅供人工决策, 本通道不执行)\n");
            sb.append("- 置信度: ").append(confidence).append('\n');
            sb.append("- 理由: ").append(reason).append("\n\n");

            sb.append("## 原工单\n\n");
            sb.append("- 服务: ").append(r.service()).append(" · 状态: ").append(r.status()).append('\n');
            sb.append("- 异常: ").append(r.exception()).append('\n');
            sb.append("- 位置: ").append(r.location()).append(" · 锚点: ").append(r.anchorKey()).append('\n');
            sb.append("- 指纹: `").append(r.fingerprint()).append("`\n");
            sb.append("- 原根因: ").append(orDash(r.rootCause())).append('\n');
            sb.append("- 原备注: ").append(orDash(r.note())).append('\n');
            sb.append("- 历史累计: ").append(r.hitCount()).append(" 次 · ")
                    .append(SlsErrorPuller.format(r.firstSeen())).append(" ~ ")
                    .append(SlsErrorPuller.format(r.lastSeen())).append("\n\n");

            sb.append("## 最近日志扫描\n\n");
            sb.append("- 时间窗: ").append(window).append(" (")
                    .append(SlsErrorPuller.format(from)).append(" ~ ").append(SlsErrorPuller.format(to)).append(")\n");
            sb.append("- 同指纹/同锚点命中: ").append(recentHits).append(" 次\n");
            sb.append("- 最近命中时间: ").append(recentLastSeen > 0
                    ? SlsErrorPuller.format(recentLastSeen) : "(无)").append('\n');
            sb.append("- 代码上下文证据来源: ").append(evidenceSource).append("\n\n");

            sb.append("## 当前代码上下文\n\n");
            sb.append("- 仓库: ").append(ctx.getRepoName() == null ? "(未定位)" : ctx.getRepoName()).append('\n');
            sb.append("- 代码版本: ").append(ctx.getGitVersion() == null ? "(未知)" : ctx.getGitVersion())
                    .append(ctx.isLineVerified() ? " · 行号已对上" : " · ⚠ 行号未对上").append('\n');
            List<CodeContext.CodeSlice> slices = ctx.getSlices() == null ? List.of() : ctx.getSlices();
            sb.append("- 切片数: ").append(slices.size()).append("\n\n");
            for (CodeContext.CodeSlice s : slices) {
                sb.append("### ").append(s.getClassName()).append('#').append(s.getMethodName())
                        .append(" (").append(s.getFile()).append(':').append(s.getStartLine()).append(")\n\n");
                sb.append("```java\n").append(s.getCode() == null ? "" : s.getCode()).append("\n```\n\n");
            }

            sb.append("## LLM 判定\n\n");
            if (!diagnose) {
                sb.append("(本次 diagnose=false, 未调 LLM; 结论仅来自日志扫描)\n");
            } else if (verdict == null) {
                sb.append("(LLM 未产出有效判定; 已降级为日志扫描结论)\n");
            } else {
                sb.append("- 原始 verdict: ").append(verdict.verdictLabel()).append('\n');
                sb.append("- 原始建议: ").append(verdict.actionLabel()).append('\n');
                sb.append("- 原始置信度: ").append(verdict.confidenceLabel()).append('\n');
                sb.append("- 原始理由: ").append(orDash(verdict.getReason())).append('\n');
            }
            sb.append("\n## 边界声明\n\n").append(BOUNDARY).append("。\n");
            sb.append("后续动作需人工显式执行: 标状态走 POST /admin/{afNo}/status, 豁免规则启停走 /admin/exemptions/{id}/disable|enable。\n");
            Files.writeString(file, sb.toString(), StandardCharsets.UTF_8);
            return file;
        } catch (Exception ex) {
            log.warn("[recheck][{}] 报告落盘失败(不阻断): {}", afNo, ex.getMessage());
            return null;
        }
    }

    private static RecheckResult errorResult(String afNo, String service, String status,
                                             String verdict, String error) {
        return new RecheckResult(afNo, service, status, verdict, "MANUAL_REVIEW", "low",
                error, 0, 0L, null, false, null, error);
    }

    private static String orDash(String s) {
        return s == null || s.isBlank() ? "(未产出)" : s;
    }

    /** 解析 7d/24h/30m; 非法或越界返回 -1。上限 30d 是成本护栏, 不是 SLS 保留期承诺。 */
    public static long parseWindowSeconds(String window) {
        if (window == null || window.isBlank()) {
            return DEFAULT_WINDOW_SECONDS;
        }
        Matcher m = WINDOW.matcher(window.trim().toLowerCase(Locale.ROOT));
        if (!m.matches()) {
            return -1;
        }
        long n;
        try {
            n = Long.parseLong(m.group(1));
        } catch (NumberFormatException ex) {
            return -1;
        }
        if (n <= 0) {
            return -1;
        }
        long sec = switch (m.group(2)) {
            case "d" -> n * 24 * 3600;
            case "h" -> n * 3600;
            case "m" -> n * 60;
            default -> -1;
        };
        if (sec < MIN_WINDOW_SECONDS || sec > MAX_WINDOW_SECONDS) {
            return -1;
        }
        return sec;
    }

    /** 批量复查结果。outcome: OK / BUSY / REFUSED */
    public record RecheckBatch(String outcome, String window, int count,
                               List<RecheckResult> results, String boundary, String error) {

        static RecheckBatch busy(String window) {
            return new RecheckBatch("BUSY", window, 0, List.of(), BOUNDARY,
                    "已有复查在执行中(分钟级: SLS 拉取 + 可选 LLM 判定), 等它结束再发下一批");
        }

        static RecheckBatch refused(String window, String error) {
            return new RecheckBatch("REFUSED", window, 0, List.of(), BOUNDARY, error);
        }
    }

    /**
     * 单条复查结果。
     *
     * @param verdict          STILL_PRESENT / LIKELY_FIXED / NO_RECENT_HITS / INSUFFICIENT_EVIDENCE / NOT_FOUND / ERROR
     * @param recommendedAction 仅供人工决策, 本通道不执行
     * @param recentHits       指定时间窗内同指纹/同锚点命中数(客观事实)
     * @param evidenceSource   RECENT_SLS / REPORT_RAW / LEDGER
     * @param diagnosed        是否获得了 LLM 判定(不等于 diagnose 入参; LLM 失败时为 false)
     */
    public record RecheckResult(String afNo, String service, String status, String verdict,
                                String recommendedAction, String confidence, String reason,
                                int recentHits, long recentLastSeen, String evidenceSource,
                                boolean diagnosed, String reportPath, String error) {
    }
}