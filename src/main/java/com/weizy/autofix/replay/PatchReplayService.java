package com.weizy.autofix.replay;

import com.weizy.autofix.config.AutoFixProperties;
import com.weizy.autofix.context.CodeContext;
import com.weizy.autofix.context.CodeContextProvider;
import com.weizy.autofix.ledger.FixRecordStore;
import com.weizy.autofix.ledger.FixRecordStore.FixRecord;
import com.weizy.autofix.ledger.Pattern;
import com.weizy.autofix.llm.LlmClient;
import com.weizy.autofix.llm.LlmDiagnosis;
import com.weizy.autofix.llm.TokenMeter;
import com.weizy.autofix.patch.PatchFlow;
import com.weizy.autofix.pipeline.PatternMatcher;
import com.weizy.autofix.report.ReportWriter;
import com.weizy.autofix.signal.ErrorEvent;
import com.weizy.autofix.signal.FingerprintAggregator;
import com.weizy.autofix.signal.SlsErrorPuller;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * T3 存量工单补丁回放: 按台账既有事实重跑一遍「上下文 -> 诊断 -> 补丁链路」, 强制停在 dry-run。
 *
 * 为什么需要它: 补丁链路的自然触发条件很苛刻(新指纹 + 过豁免 + 过退避 + 过观察态),
 * 干跑 6 天只触发 3 次(且全 ABORTED)。按这个频率攒够"补丁质量行不行"的判断样本要数周,
 * 而台账里已经躺着几十条带完整证据的存量工单——回放就是把它们当样本池复用。
 *
 * 回放是**验证不是修复**, 四条边界(缺一不可, 违反任意一条回放就变成了未经确认的生产动作):
 * ① 不推卡片(群里的人不该被一次内部验证刷屏);
 * ② 不进 pattern_case(成熟度只认真实修复, 回放样本会把回滚率/案例数灌水);
 * ③ 不写台账 patch 列、不改工单状态(台账记的是"这条问题交付了什么", 回放什么都没交付);
 * ④ 结果只写独立报告(reports/replay/ 下的不可变快照), 不覆盖原工单报告。
 *
 * 与流水线 dry-run 的区别: 流水线试跑是**新拉一轮日志**走全链路, 回放是**按台账重建历史现场**。
 * 因此 LLM 诊断是真的重跑(台账不存 patch 原文, 只存结论), 而 PatchFlow 以 pipelineDryRun=true
 * 复用——它天然把链路停在"不碰远端"的分界线上, 也天然跳过 pattern_case 记账。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class PatchReplayService {

    private static final DateTimeFormatter SNAP_TS = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");
    /** 回放不构造也不推送卡片; 报告里这一栏显式写明, 而不是留空让人以为渲染失败 */
    private static final String CARD_PLACEHOLDER = "(回放通道: 不构造卡片, 不推送钉钉)";

    private final FixRecordStore ledger;
    private final AutoFixProperties props;
    private final ReportWriter reportWriter;
    private final CodeContextProvider contextProvider;
    private final PatternMatcher patternMatcher;
    private final LlmClient llmClient;
    private final PatchFlow patchFlow;
    private final SlsErrorPuller puller;

    /** 单飞闸门: 补丁链路是分钟级动作且同一服务共享一个 worktree 路径, 并发回放会互相踩 */
    private final AtomicBoolean running = new AtomicBoolean(false);

    /**
     * 回放一条工单。同步返回(分钟级: LLM 诊断 + worktree 编译/单测 gate)。
     * 任何异常都在内部收敛为 ERROR 结果——回放是旁路验证, 不该把异常抛回 HTTP 层变成 500 空响应。
     */
    public ReplayResult replay(String afNo) {
        long t0 = System.currentTimeMillis();
        if (!running.compareAndSet(false, true)) {
            return ReplayResult.abort(afNo, null, "BUSY",
                    "已有回放在执行中(补丁链路分钟级, 且同一服务共享 worktree), 等它结束再发下一条");
        }
        try {
            // 任务级 token 计量: 回放跑的是与常规流水线同一套 LLM 调用链(诊断 + N 轮审查/修订),
            // 但回放会**重跑诊断**而不是复用台账旧结论, 所以同一工单两次回放的 token 数会不同。
            // 这正是复测结果有方差的原因——有了计量才能把"结论变了"与"花的钱变了"分开看
            TokenMeter.begin(afNo);
            ReplayResult r = doReplay(afNo, t0);
            log.info("[replay][{}] 完成: {} · 证据={} · 耗时 {}ms · 快照={}",
                    afNo, r.outcome(), r.hydration(), r.elapsedMs(), r.snapshotPath());
            return r;
        } catch (Exception ex) {
            log.error("[replay][{}] 回放异常: {}", afNo, ex.getMessage(), ex);
            return ReplayResult.abort(afNo, null, "ERROR", "回放异常: " + ex.getMessage());
        } finally {
            // 先结算 token 再释放单飞闸门: 汇总日志属于本次回放的产出, 而闸门一放开
            // 下一条回放就可能开始, 两次的日志会交错到对方的区间里
            TokenMeter.end();
            running.set(false);
        }
    }

    private ReplayResult doReplay(String afNo, long t0) {
        Optional<FixRecord> opt = ledger.byAfNo(afNo);
        if (opt.isEmpty()) {
            return ReplayResult.abort(afNo, null, "NOT_FOUND", "台账里没有这条工单");
        }
        FixRecord r = opt.get();
        // off 是"本工程不跑补丁链路"的总开关, 回放也不越过它(否则配置就失去一票否决的意义)
        if (props.getPatch().off()) {
            return ReplayResult.abort(afNo, r.service(), "REFUSED",
                    "patch.mode=off(纯诊断形态), 无补丁链路可回放; 要回放先把 mode 配成 dry-run");
        }

        Hydration h = hydrate(r);
        FingerprintAggregator.AggregatedError agg = FingerprintAggregator.AggregatedError.ofReplay(
                r.fingerprint(), h.event(), r.hitCount(), r.firstSeen(), r.lastSeen(), r.env());
        CodeContext ctx = contextProvider.build(agg);
        Optional<Pattern> pattern = patternMatcher.matchReadOnly(agg);
        Optional<LlmDiagnosis> diagnosis = llmClient.diagnose(agg, ctx, pattern);

        // 底稿必须先落盘: PatchFlow 的分级/审查证据链走 appendSection, 而它在文件不存在时
        // 只 WARN 不写(证据链会静默丢失)。回放的全部价值就在这条链上, 不能丢。
        // dryRun=true → 落 reports/dryrun/, 与原工单报告目录隔离
        Path base = reportWriter.write(afNo, agg, ctx, diagnosis, CARD_PLACEHOLDER, true);
        reportWriter.appendSection(afNo, true, banner(r, h, ctx, pattern, diagnosis));

        PatchFlow.PatchFlowResult pr = null;
        String skip = null;
        if (!patchFlow.shouldReplay(diagnosis.isPresent(),
                diagnosis.map(LlmDiagnosis::patchReady).orElse(false))) {
            skip = diagnosis.isEmpty()
                    ? "LLM 未产出有效诊断, 补丁链路无从起跑"
                    : "诊断置信度 " + diagnosis.get().confidenceLabel() + " 不具备补丁资格(patchReady=false)";
        } else {
            // 仓库路径与流水线同口径: 上下文实测路径优先(CodeContextProvider 已验过存在), 缺失退配置映射
            String repoPath = ctx.getRepoPath() != null && !ctx.getRepoPath().isBlank()
                    ? ctx.getRepoPath() : props.getRepos().get(r.service());
            // 第 8 个参数恒为 true: 回放的"强制 dry-run"就落在这一行, 不读配置、不看模式。
            // 第 7 个是 ctx.isLineVerified()——回放走与流水线同一套 CodeContextProvider,
            // 所以回放里 PASSED 的判据与真实流水线完全一致(这正是回放能当验证手段的前提)
            pr = patchFlow.run(afNo, r.service(), repoPath == null ? null : Path.of(repoPath),
                    diagnosis.get().getPatch(), pattern, diagnosis.get(), ctx.isLineVerified(), true);
            // 到此为止**不碰台账**: 不调 updatePatchInfo / markStatus, 不推卡片, 不记 pattern_case
        }

        long elapsed = System.currentTimeMillis() - t0;
        String outcome = pr != null ? pr.outcome() : "NOT_ELIGIBLE";
        reportWriter.appendSection(afNo, true,
                conclusion(r, h, ctx, pattern, diagnosis, outcome, pr, skip, elapsed));
        Path snapshot = snapshot(afNo, base);
        return new ReplayResult(afNo, r.service(), outcome,
                pr != null ? pr.note() : skip,
                pr == null ? null : pr.radius(),
                pr == null ? 0 : pr.reviewRounds(),
                h.source(), h.detail(),
                pattern.map(Pattern::key).orElse(null),
                diagnosis.map(LlmDiagnosis::confidenceLabel).orElse(null),
                base.toString(), snapshot == null ? null : snapshot.toString(),
                elapsed, null);
    }

    // ==================== 现场重建 ====================

    /**
     * 重建 ErrorEvent。优先从原工单报告的「错误证据」块取回原始日志再解析——那是完整现场
     * (堆栈帧/异常消息/SQL 全在), 诊断输入与生产同构; 报告缺失或解析不出(纯文本类 ERROR)
     * 才退回台账字段合成, 并把降级事实写进报告(证据不足的诊断结论必须能被人识别出来)。
     */
    Hydration hydrate(FixRecord r) {
        String raw = readEvidence(r);
        if (raw != null) {
            ErrorEvent e = puller.parse(r.service(), raw, r.lastSeen(), null);
            if (e != null) {
                return new Hydration(e, "REPORT_RAW",
                        "原工单报告「错误证据」块重解析(完整堆栈/异常消息/SQL, 与生产输入同构)");
            }
        }
        return new Hydration(synthesize(r), "LEDGER",
                "台账字段合成(exception + location + anchor_key), 无堆栈无异常消息, 诊断证据弱于生产");
    }

    private String readEvidence(FixRecord r) {
        Path p = r.reportPath() != null && !r.reportPath().isBlank()
                ? Path.of(r.reportPath())
                : reportWriter.reportDir(false).resolve(r.afNo() + ".md");
        try {
            return Files.isRegularFile(p) ? extractEvidence(Files.readString(p, StandardCharsets.UTF_8)) : null;
        } catch (Exception ex) {
            log.warn("[replay][{}] 原报告读取失败({}), 退回台账合成: {}", r.afNo(), p, ex.getMessage());
            return null;
        }
    }

    /** 取报告里 "## 错误证据" 之后第一个围栏块的正文(ReportWriter 固定把 raw 放在那里) */
    static String extractEvidence(String report) {
        if (report == null) {
            return null;
        }
        int head = report.indexOf("## 错误证据");
        if (head < 0) {
            return null;
        }
        int open = report.indexOf("```", head);
        if (open < 0) {
            return null;
        }
        int start = report.indexOf('\n', open);
        if (start < 0) {
            return null;
        }
        int close = report.indexOf("\n```", start);
        if (close < 0) {
            return null;
        }
        String raw = report.substring(start + 1, close);
        return raw.isBlank() ? null : raw;
    }

    /** 台账字段合成事件: 只填下游真会读的字段, 缺失的一律留空(不编造证据) */
    ErrorEvent synthesize(FixRecord r) {
        String file = null;
        int line = 0;
        String loc = r.location();
        if (loc != null) {
            int c = loc.lastIndexOf(':');
            if (c > 0 && c < loc.length() - 1) {
                file = loc.substring(0, c);
                try {
                    line = Integer.parseInt(loc.substring(c + 1).trim());
                } catch (NumberFormatException ignored) {
                    // location 也可能是 logger 名(无行号), 那种情况按"行号未知"处理
                }
            }
        }
        String anchorFqcn = anchorFqcn(r.anchorKey());
        List<String> frames = new ArrayList<>();
        String frame = syntheticFrame(r.anchorKey(), file, line);
        if (frame != null) {
            frames.add(frame);
        }
        return ErrorEvent.builder()
                .logstore(r.service())
                .raw("(回放重建: 原始日志未留存, 证据取自台账字段)")
                .timestamp(r.lastSeen())
                .timeText(SlsErrorPuller.format(r.lastSeen()))
                .level("ERROR")
                .logger(anchorFqcn)
                .file(file)
                .line(line)
                .message("(回放) 台账根因: " + (r.rootCause() == null || r.rootCause().isBlank()
                        ? "(未产出)" : r.rootCause()))
                .exceptionType(r.exception())
                .businessFrames(frames)
                .stackLines(new ArrayList<>())
                .build();
    }

    /**
     * anchor_key(类全名#方法) + location(文件:行) 反推一条业务帧, 让代码切片仍能定位到方法。
     *
     * 行号只在"location 的文件名 == 锚点类文件"时才带上: location 记的是**日志打点**位置,
     * 全局异常处理器打的日志(如 CloudManageApiExceptionHandler.java:29)那个行号属于另一个类,
     * 喂进去会污染 CodeContextProvider 的版本择优(它按行号是否落在方法体内给候选引用打分)。
     * 行号未知时留空, parseLine 得 -1, 切片退化为按方法名全文定位——诚实但不误导。
     */
    static String syntheticFrame(String anchorKey, String file, int line) {
        if (anchorKey == null || !anchorKey.contains("#")) {
            return null;
        }
        int h = anchorKey.lastIndexOf('#');
        String fqcn = anchorKey.substring(0, h).trim();
        String method = anchorKey.substring(h + 1).trim();
        if (fqcn.isEmpty() || method.isEmpty() || !fqcn.contains(".")) {
            return null;
        }
        String outer = fqcn.contains("$") ? fqcn.substring(0, fqcn.indexOf('$')) : fqcn;
        String simple = outer.substring(outer.lastIndexOf('.') + 1);
        String frameFile = simple + ".java";
        boolean lineUsable = line > 0 && frameFile.equals(file);
        return fqcn + "." + method + "(" + frameFile + (lineUsable ? ":" + line : "") + ")";
    }

    private static String anchorFqcn(String anchorKey) {
        if (anchorKey == null || !anchorKey.contains("#")) {
            return null;
        }
        return anchorKey.substring(0, anchorKey.lastIndexOf('#'));
    }

    // ==================== 报告 ====================

    private String banner(FixRecord r, Hydration h, CodeContext ctx,
                          Optional<Pattern> pattern, Optional<LlmDiagnosis> diagnosis) {
        StringBuilder sb = new StringBuilder("\n## 回放说明(T3 补丁回放, 非生产工单)\n\n");
        sb.append("- 本文是 **回放产物**: 按台账既有事实重建现场, 重跑诊断与补丁链路, 强制 dry-run。\n");
        sb.append("- 原工单: ").append(r.afNo()).append(" · ").append(r.service())
                .append(" · ").append(r.exception()).append('\n');
        sb.append("- 指纹: `").append(r.fingerprint()).append("` · 累计 ").append(r.hitCount())
                .append(" 次 · ").append(SlsErrorPuller.format(r.firstSeen()))
                .append(" ~ ").append(SlsErrorPuller.format(r.lastSeen())).append('\n');
        sb.append("- 台账状态: ").append(r.status()).append("(回放**不改**状态, 不写 patch 列)\n");
        sb.append("- 证据来源: ").append(h.source()).append(" —— ").append(h.detail()).append('\n');
        sb.append("- 代码上下文: ").append(ctx.getRepoName() == null ? "(未定位到仓库)"
                        : ctx.getRepoName() + " · " + ctx.getGitVersion()
                        + (ctx.isLineVerified() ? " · 行号已对上" : " · ⚠ 行号未对上"))
                .append(" · 切片 ").append(ctx.getSlices() == null ? 0 : ctx.getSlices().size()).append(" 段\n");
        sb.append("- 模式命中: ").append(pattern.map(Pattern::key).orElse("无"))
                .append("(只读匹配, 不计入命中率统计)\n");
        sb.append("- 诊断: ").append(diagnosis.map(d -> d.confidenceLabel()
                        + (d.patchReady() ? "(具备补丁资格)" : "(不具备补丁资格)"))
                .orElse("未产出")).append('\n');
        sb.append("- 边界: 不推卡片 · 不进 pattern_case · 不写台账 · 不建分支不提 MR\n");
        return sb.toString();
    }

    private String conclusion(FixRecord r, Hydration h, CodeContext ctx, Optional<Pattern> pattern,
                              Optional<LlmDiagnosis> diagnosis, String outcome,
                              PatchFlow.PatchFlowResult pr, String skip, long elapsedMs) {
        StringBuilder sb = new StringBuilder("\n## 回放结论\n\n");
        sb.append("- 结果: **").append(outcome).append("**")
                .append(pr == null ? "" : " — " + pr.brief()).append('\n');
        if (pr != null && pr.note() != null) {
            sb.append("- 说明: ").append(pr.note()).append('\n');
        }
        if (pr != null && pr.radius() != null) {
            sb.append("- 变更半径: ").append(pr.radius())
                    .append(" · 审查 ").append(pr.reviewRounds()).append(" 轮\n");
        }
        if (skip != null) {
            sb.append("- 未进链路原因: ").append(skip).append('\n');
        }
        sb.append("- 回放耗时: ").append(String.format(java.util.Locale.ROOT, "%.1f", elapsedMs / 1000.0))
                .append(" 秒 · 时间 ").append(LocalDateTime.now().format(SNAP_TS)).append('\n');
        sb.append("- 边界声明: 本次为强制 dry-run 回放, 未推卡片、未建分支、未提 MR、")
                .append("未写台账 patch 列、未记 pattern_case; 补丁是否可用由人判断。\n");
        return sb.toString();
    }

    /**
     * 落一份不可变快照到 reports/replay/{afNo}-{时间}.md。
     *
     * reports/dryrun/{afNo}.md 是**工作底稿**(PatchFlow 的 appendSection 只认这个路径),
     * 同一工单第二次回放会覆盖它; 快照才是"这次回放得到了什么"的留存,
     * prompt 迭代前后对比靠的是快照, 不是底稿。快照失败只 WARN(结论已在底稿与日志里)。
     */
    private Path snapshot(String afNo, Path base) {
        try {
            Path dir = Path.of(props.getWorkdir(), "reports", "replay");
            Files.createDirectories(dir);
            Path to = dir.resolve(afNo + "-" + LocalDateTime.now().format(SNAP_TS) + ".md");
            Files.copy(base, to, StandardCopyOption.REPLACE_EXISTING);
            return to;
        } catch (Exception ex) {
            log.warn("[replay][{}] 快照落盘失败(不阻断): {}", afNo, ex.getMessage());
            return null;
        }
    }

    /** 现场重建结果: 事件 + 证据来源(REPORT_RAW 完整现场 / LEDGER 台账合成) */
    record Hydration(ErrorEvent event, String source, String detail) {
    }

    /**
     * 回放结果(HTTP 响应与批量统计的数据源)。
     *
     * @param outcome PATCHED / ABORTED / REVIEW_FAILED / REDLINE / SKIPPED(PatchFlow 口径)
     *                + NOT_ELIGIBLE(诊断缺失或无补丁资格) / NOT_FOUND / REFUSED / BUSY / ERROR(回放通道口径)
     * @param error   通道级失败原因(工单不存在/被拒/并发/异常); 正常回放为 null
     */
    public record ReplayResult(String afNo, String service, String outcome, String note, String radius,
                               int reviewRounds, String hydration, String hydrationDetail,
                               String patternKey, String confidence, String reportPath,
                               String snapshotPath, long elapsedMs, String error) {

        static ReplayResult abort(String afNo, String service, String outcome, String error) {
            return new ReplayResult(afNo, service, outcome, error, null, 0, null, null,
                    null, null, null, null, 0, error);
        }

        /** 是否真跑到了补丁链路(区分"补丁质量结论"与"通道没跑通") */
        public boolean patchAttempted() {
            return error == null && !"NOT_ELIGIBLE".equals(outcome);
        }
    }
}
