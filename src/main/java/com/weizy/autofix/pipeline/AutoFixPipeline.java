package com.weizy.autofix.pipeline;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.weizy.autofix.card.CardBuilder;
import com.weizy.autofix.card.DingTalkCardSender;
import com.weizy.autofix.config.AutoFixProperties;
import com.weizy.autofix.detect.TransiencyDetector;
import com.weizy.autofix.context.CodeContext;
import com.weizy.autofix.context.CodeContextProvider;
import com.weizy.autofix.exempt.ExemptionStore;
import com.weizy.autofix.ledger.FixRecordStore;
import com.weizy.autofix.ledger.Pattern;
import com.weizy.autofix.ledger.ResolveStatus;
import com.weizy.autofix.llm.LlmClient;
import com.weizy.autofix.llm.LlmDiagnosis;
import com.weizy.autofix.llm.TokenMeter;
import com.weizy.autofix.patch.PatchFlow;
import com.weizy.autofix.report.ReportWriter;
import com.weizy.autofix.signal.ErrorEvent;
import com.weizy.autofix.signal.FingerprintAggregator;
import com.weizy.autofix.signal.SlsErrorPuller;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 主流水线: 拉取 -> 指纹聚合 -> 豁免拦截 -> 延迟确认(发版瞬时观察) -> 状态感知退避
 * -> 代码上下文 -> LLM 诊断 -> 卡片推送 -> 报告/台账。
 *
 * 三个降噪环节的顺序是有讲究的: 豁免/观察/退避都必须在建上下文、调 LLM **之前**,
 * 否则“不推送”只是省了卡片, 最贵的 git 读文件与模型调用照样跑了一遍。
 *
 * 全部处理成功后才推进游标; 单条失败不影响其他条目。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class AutoFixPipeline {

    private final AutoFixProperties props;
    private final SlsErrorPuller puller;
    private final FingerprintAggregator aggregator;
    private final CodeContextProvider contextProvider;
    private final LlmClient llmClient;
    private final CardBuilder cardBuilder;
    private final DingTalkCardSender cardSender;
    private final ReportWriter reportWriter;
    private final FixRecordStore ledger;
    private final ExemptionStore exemptions;
    private final PatternMatcher patternMatcher;
    private final PatchFlow patchFlow;
    private final TransiencyDetector transiency;
    private final AutoFixTierClassifier tierClassifier;

    private final ObjectMapper mapper = new ObjectMapper();
    private final java.util.concurrent.atomic.AtomicBoolean running = new java.util.concurrent.atomic.AtomicBoolean(false);

    @Scheduled(fixedDelayString = "${autofix.schedule.fixed-delay-ms:1800000}", initialDelayString = "15000")
    public void scheduledRun() {
        runOnce();
    }

    /** 执行一轮; 返回结果摘要(供 /run/now 展示) */
    public Map<String, Object> runOnce() {
        return runOnce(false);
    }

    /**
     * @param dryRun 试跑: 忽略且不推进游标、绕过去重、不推卡片、不写台账,
     *               报告落 reports/dryrun/。用于改完代码后做端到端验证:
     *               不往钉钉群刷消息, 也不污染台账(台账是降噪去重的唯一依据,
     *               试跑写进去会把后续真实推送压掉)。
     *               代价: 会对窗口内每个指纹都调一次 LLM。
     */
    public Map<String, Object> runOnce(boolean dryRun) {
        Map<String, Object> summary = new HashMap<>();
        if (!running.compareAndSet(false, true)) {
            summary.put("status", "BUSY");
            return summary;
        }
        long to = System.currentTimeMillis() / 1000;
        // 试跑固定用回看窗口: 真实游标已被定时任务推到刚才, 不重置就拉不到历史错误
        long from = dryRun ? to - props.getSls().getLookbackMinutes() * 60L
                : loadCursor(props.getSls().getLookbackMinutes() * 60L, to);
        try {
            List<ErrorEvent> events = puller.pull(from, to);
            List<FingerprintAggregator.AggregatedError> aggs = aggregator.aggregate(events);
            int pushed = 0;
            int deduped = 0;
            int failed = 0;
            int exempted = 0;
            int exemptedEvents = 0;
            int patternMatched = 0;
            // V2.2 补丁链路产出计数(日报口径: MR 待合入数是关键运营指标)
            int patched = 0;
            int mrCreated = 0;
            int reviewFailed = 0;
            int patchAborted = 0;
            // 审查环境故障单独计数: 混进 reviewFailed 会让人以为"补丁质量不行",
            // 而实际该修的是工具链(2026-11-06 多模块仓库无根 pom 事故)
            int infraFailed = 0;
            int observed = 0;
            int deferred = 0;
            // 轮级 token 汇总: 每条指纹是一个任务, 在 for 的 finally 里把任务结算累加进来
            TokenMeter.Tally roundTally = new TokenMeter.Tally();
            int patchBudget = props.getPatch().getMaxPerRun();
            // 诊断预算: 与 patchBudget 同机制, 但管的是"建上下文+调 LLM+推卡片"这三件贵且
            // 不可逆的事(patchBudget 只管补丁链路)。接入新 logstore 的首轮靠它兜底
            int diagnoseBudget = props.getPipeline().getMaxDiagnosePerRun();
            // 规则 -> 命中事件数: 汇总卡与 /run/now 靠它回答"哪条豁免规则吞得最多"
            Map<String, Integer> exemptByRule = new LinkedHashMap<>();
            // 只收未标 expected 的规则命中量, 供占比告警使用。与 exemptByRule 分开而不是
            // 共用一个带标记的结构: 两个口径都要完整保留(全量进汇总卡, 非刻意进告警),
            // 合到一起会让读日志的人自己去做减法
            Map<String, Integer> unexpectedExemptByRule = new LinkedHashMap<>();
            int unexpectedExemptEvents = 0;
            List<String> failedItems = new ArrayList<>();
            List<String> dryRunReports = new ArrayList<>();
            // 观察态到期复查(事件处理之前): 归零的归档 TRANSIENT, 再现的升级正常链路。
            // 主动扫描而非等再现触发 —— 未再现的观察态才不会永远挂在台账里
            Map<String, Integer> transiencyReview = dryRun ? Map.of() : reviewDueObservations();
            for (FingerprintAggregator.AggregatedError agg : orderByDiagnosePriority(aggs)) {
                // 任务级 token 计量的边界 = 一条指纹的处理。begin 时只有指纹(afNo 要等豁免/退避
                // 判定之后才生成), 生成后由 processOne 内部 rename 补写。早退路径(豁免/退避/观察态)
                // 一次 LLM 都不调, end() 对零调用静默, 不会刷出成百行 "0 tokens" 淹没真实消耗。
                // begin 放 try 之外、end 放 finally 之内: 调度线程是复用的, 漏清理会让下一条
                // 工单继承本条的计数, 而那种错误在日志上完全看不出来
                TokenMeter.begin(agg.getFingerprint());
                try {
                    Result r = processOne(agg, dryRun, patchBudget, diagnoseBudget);
                    if (r.patternKey() != null) {
                        patternMatched++;
                    }
                    // 预算只在**真的跑了诊断**时扣减。豁免/延迟确认/退避/顺延四条早退路径
                    // 一次 LLM 都没调, 让它们占名额等于把预算白送给噪声——实测有过连续 31 轮
                    // 100% 被豁免吃光, 若在循环前预扣名额, 真出问题时一条都诊断不了
                    if (r.outcome() == Outcome.PUSHED || r.outcome() == Outcome.DRY_RUN) {
                        diagnoseBudget--;
                    }
                    if (r.patchResult() != null && r.patchResult().attempted()) {
                        patchBudget--; // mvn compile 分钟级: 单轮限额是防整轮被拖死的硬护栏
                    }
                    switch (r.patchOutcome()) {
                        case "PATCHED" -> patched++;
                        case "MR_CREATED" -> mrCreated++;
                        case "MR_FALLBACK" -> mrCreated++;
                        case "REVIEW_FAILED", "REDLINE" -> reviewFailed++;
                        case "INFRA_FAILED" -> infraFailed++;
                        case "ABORTED", "SKIPPED" -> patchAborted++;
                        default -> { /* NONE: 未进补丁链路, 不计数 */ }
                    }
                    switch (r.outcome()) {
                        case PUSHED -> pushed++;
                        case DEDUPED -> deduped++;
                        case OBSERVED -> observed++;
                        case DEFERRED -> deferred++;
                        case EXEMPTED -> {
                            exempted++;
                            exemptedEvents += agg.getCount();
                            exemptByRule.merge(r.note(), agg.getCount(), Integer::sum);
                            // 占比告警只看未背书的部分: 刻意豁免(支付/退款链路)的量是团队已决议
                            // 不治理的, 算进来会让这道闸每轮都红(实测 100% 被 Pingpp 一条吞光),
                            // 红久了就没人看, 而它本该抓的是"新规则悄悄吞真 bug"
                            if (!r.exemptExpected()) {
                                unexpectedExemptEvents += agg.getCount();
                                unexpectedExemptByRule.merge(r.note(), agg.getCount(), Integer::sum);
                            }
                        }
                        case DRY_RUN -> dryRunReports.add(r.reportPath());
                    }
                } catch (Exception ex) {
                    failed++;
                    // 失败项进摘要: 不依赖日志文件也能从 /run/now 看到哪条没处理成
                    failedItems.add(agg.getLast().getLogstore() + "/"
                            + agg.getLast().getExceptionType() + ": " + ex.getMessage());
                    log.error("[{}] 处理失败: {}", agg.getFingerprint(), ex.getMessage(), ex);
                } finally {
                    // 异常路径也必须结算: 抛异常前很可能已经调过诊断(那笔 token 已经计费了)
                    roundTally.add(TokenMeter.end());
                }
            }
            warnIfExemptionSwallowsTooMuch(events.size(), exemptedEvents,
                    unexpectedExemptEvents, unexpectedExemptByRule);
            if (deferred > 0) {
                // 与豁免超阈值同级告警: 触发即意味着信号量超出单轮处理能力,
                // 要么是新接了大流量 logstore, 要么线上真在批量出错——两种都得有人看
                log.warn("本轮 {} 个指纹因诊断预算用尽被顺延(上限 {}), 未建上下文/未调 LLM/未推卡片; "
                                + "若持续出现说明信号源量级已超单轮处理能力",
                        deferred, props.getPipeline().getMaxDiagnosePerRun());
            }
            // 状态自动推进必须在游标落盘前: 一旦 saveCursor 成功而推进失败,
            // 下一轮的 last_seen 已经刷新, 静默阈值会被推远, 问题永远转不成 SILENT
            Map<String, Integer> autoStatus = dryRun ? Map.of() : advanceResolveStatus(events.size());
            // 试跑不动游标: 否则真实定时任务会跳过这段窗口, 造成永久漏报
            if (!dryRun) {
                saveCursor(to);
            }
            summary.put("status", "OK");
            summary.put("dryRun", dryRun);
            summary.put("window", SlsErrorPuller.format(from) + " ~ " + SlsErrorPuller.format(to));
            summary.put("events", events.size());
            summary.put("fingerprints", aggs.size());
            summary.put("pushed", pushed);
            summary.put("deduped", deduped);
            summary.put("exempted", exempted);
            summary.put("failed", failed);
            if (observed > 0) {
                summary.put("observed", observed);
            }
            if (deferred > 0) {
                summary.put("deferred", deferred);
                summary.put("diagnoseBudget", props.getPipeline().getMaxDiagnosePerRun());
            }
            if (!transiencyReview.isEmpty()) {
                summary.put("transiencyReview", transiencyReview);
            }
            if (patternMatched > 0) {
                summary.put("patternMatched", patternMatched);
            }
            if (mrCreated > 0 || patched > 0 || reviewFailed > 0 || patchAborted > 0 || infraFailed > 0) {
                summary.put("patch", Map.of("patched", patched, "mrCreated", mrCreated,
                        "reviewFailed", reviewFailed, "aborted", patchAborted,
                        "infraFailed", infraFailed));
            }
            // 轮级 LLM 消耗: 零调用时不输出——豁免吃掉整轮的场景(实测有过 39/39 全豁免)
            // 不该多一行没信息量的汇总
            if (!roundTally.isEmpty()) {
                log.info("本轮 LLM 消耗汇总: {}", roundTally.describe());
                summary.put("llmTokens", roundTally.toMap());
            }
            if (exemptedEvents > 0) {
                summary.put("exemptedEvents", exemptedEvents);
                summary.put("exemptByRule", exemptByRule);
                // 两者相等时不输出: 全部未背书是常态, 多一个同值字段只是噪声。
                // 不相等才意味着本轮有刻意豁免参与, 此时必须能从 /run/now 看出告警算的是哪一部分
                if (unexpectedExemptEvents != exemptedEvents) {
                    summary.put("unexpectedExemptEvents", unexpectedExemptEvents);
                }
            }
            if (!autoStatus.isEmpty()) {
                summary.putAll(autoStatus);
            }
            if (!failedItems.isEmpty()) {
                summary.put("failedItems", failedItems);
            }
            if (!dryRunReports.isEmpty()) {
                summary.put("dryRunReports", dryRunReports);
            }
            log.info("本轮完成: {}", summary);
        } catch (Exception ex) {
            log.error("拉取失败(游标不推进): {}", ex.getMessage());
            summary.put("status", "PULL_FAILED");
            summary.put("error", ex.getMessage());
        } finally {
            running.set(false);
        }
        return summary;
    }

    /**
     * 单条处理结果。用 record 而不是把字段挂在 enum 上:
     * enum 常量是单例, 往它身上写字段会让多条结果互相覆盖(只剩最后一条)。
     *
     * @param note        EXEMPTED 时是命中的豁免规则标识, 其余情况是决策原因(仅供日志与摘要)
     * @param patternKey  命中的模式 key(未命中为 null)——本轮模式命中统计的数据源
     * @param patchResult 补丁链路结果(未进链路为 null)——补丁统计与预算扣减的数据源
     * @param exemptExpected 仅 EXEMPTED 有意义: 命中的规则是否已标为刻意豁免。
     *                    true 时该条命中量不计入豁免占比告警(详见 ExemptionStore 类注释)
     */
    record Result(Outcome outcome, String reportPath, String note, String patternKey,
                  PatchFlow.PatchFlowResult patchResult, boolean exemptExpected) {

        /**
         * 非豁免路径用不到 exemptExpected, 给个五参便捷构造, 避免其余六处调用点全填 false
         * (填了也没意义, 反而把真正需要传值的那一处淹没掉)。只有 EXEMPTED 走六参形式。
         */
        Result(Outcome outcome, String reportPath, String note, String patternKey,
               PatchFlow.PatchFlowResult patchResult) {
            this(outcome, reportPath, note, patternKey, patchResult, false);
        }

        /**
         * 补丁链路 outcome: NONE(未进链路) / PATCHED / MR_CREATED / ...
         * 永不返回 null——switch on String 对 null 直接抛 NPE, 到不了 default
         * (mode=off 时每条都会踩, 实测把 pushed/deduped 统计全部炸空)
         */
        String patchOutcome() {
            return patchResult == null ? "NONE" : patchResult.outcome();
        }
    }

    /**
     * DEFERRED: 诊断预算用尽被顺延(未建上下文/未调 LLM/未推卡片)。与 DEDUPED 分开记:
     * 前者是"还没轮到", 后者是"轮到了但按退避不该再提醒", 混在一起就看不出预算到底够不够用。
     */
    enum Outcome {PUSHED, DEDUPED, EXEMPTED, DRY_RUN, OBSERVED, DEFERRED}

    /**
     * 推送决策。把"要不要推"与"推完是什么状态"一次算完,
     * 避免调用方两处各判一次导致口径分叉。
     *
     * @param status    本次之后的解决状态; **null 表示保持原状**(仅 SILENT 复现需要改回 OPEN)
     * @param pushCount 本次是第几次提醒; push=false 时沿用原值(没提醒就不该涨计数)
     */
    record Decision(boolean push, ResolveStatus status, int pushCount, String reason) {
    }

    /**
     * 诊断预算的分配顺序: 命中次数降序。
     *
     * 预算是稀缺资源, 让高频问题先拿——一轮里刷屏 200 次的空指针与只出现 2 次的边缘错误,
     * 前者的修复价值显然更高。List.sort 是稳定排序, 同次数的保持聚合原序(即首次出现顺序)。
     *
     * 返回新 List 而不是原地排: aggs 是 aggregator 的产物, 就地改会连累调用方对顺序的假设,
     * 也把"排序"这个纯策略动作藏进一个副作用里。
     */
    static List<FingerprintAggregator.AggregatedError> orderByDiagnosePriority(
            List<FingerprintAggregator.AggregatedError> aggs) {
        List<FingerprintAggregator.AggregatedError> ordered = new ArrayList<>(aggs);
        ordered.sort(java.util.Comparator
                .comparingInt(FingerprintAggregator.AggregatedError::getCount).reversed());
        return ordered;
    }

    Result processOne(FingerprintAggregator.AggregatedError agg, boolean dryRun, int patchBudget,
                      int diagnoseBudget) {
        // ① 豁免拦截。放在最前面: 命中就不建上下文、不调 LLM, 这两步是整条链路最贵的
        // (git 多引用逐个读文件 + 一次大模型调用)。试跑仍然跑匹配但不计数不改台账,
        // 否则无法验证"这条规则到底能不能拦住它"。
        Optional<ExemptionStore.Rule> hit = exemptions.match(agg);
        if (hit.isPresent()) {
            ExemptionStore.Rule rule = hit.get();
            if (!dryRun) {
                applyExemption(agg, rule);
            }
            log.info("[{}] 豁免{}: {} 本轮 {} 次, 原因={}", agg.getFingerprint(),
                    dryRun ? "(试跑不计数)" : "", rule.label(), agg.getCount(), rule.reason());
            return new Result(Outcome.EXEMPTED, null, rule.label(), null, null, rule.expected());
        }

        // ①.5 延迟确认(发版窗口瞬时错误)。豁免之后的第二个降噪门, 在退避/上下文/LLM 之前
        // —— 发版噪声连诊断都不该跑(首夜 4 条噪声各烧一次 LLM, 换来的是无意义的连接分析)。
        // 只拦新疑似/观察中/已归档瞬时; OPEN/FIXING/终态不被吞(人工已关注的问题不重判)
        Optional<FixRecordStore.FixRecord> prev = dryRun ? Optional.empty()
                : ledger.latestByFingerprint(agg.getFingerprint());
        TransiencyDetector.Verdict tv = transiency.verdict(agg);
        if (tv.suspected()) {
            if (dryRun) {
                // 试跑不拦截(要验证完整链路), 但判定照跑留痕: 能从日志看出“实跑会不会进观察态”
                log.info("[dry-run][{}] 疑似发版瞬时(置信{}), 实跑将进观察态不推送",
                        agg.getFingerprint(), tv.confidence());
            } else if (prev.isEmpty() || prev.get().status() == ResolveStatus.TRANSIENT) {
                // 新疑似, 或已归档瞬时又再现(=又发了一次版): 进观察态, 观察窗后复查定去留。
                // TRANSIENT 复现不重推而是重新观察 —— 发版是周期性事件, 每次都短命
                String afNo = nextFreeAfNo();
                ledger.insertObservation(afNo, agg,
                        System.currentTimeMillis() / 1000
                                + props.getTransiency().getObserveMinutes() * 60L);
                log.info("[{}] 疑似发版瞬时(置信{}), 进观察态 {} 分钟: {} · span={}秒 · 本轮 {} 次",
                        afNo, tv.confidence(), props.getTransiency().getObserveMinutes(),
                        agg.getLast().location(), agg.getLastSeen() - agg.getFirstSeen(), agg.getCount());
                return new Result(Outcome.OBSERVED, null,
                        "疑似发版瞬时(观察中, 置信" + tv.confidence() + ")", null, null);
            } else if (prev.get().status() == ResolveStatus.SILENT
                    && FixRecordStore.isObservation(prev.get().note())) {
                // 观察期内再现 → 疑似被推翻, 升级正常链路: 转 OPEN + 累计。
                // 观察行的 next_remind_at(入观察+35min)此时即退避, 到期后正常推送
                ledger.bump(agg.getFingerprint(), agg.getCount(), agg.getLastSeen());
                ledger.markStatus(agg.getFingerprint(), ResolveStatus.OPEN,
                        "观察期内再现, 疑似瞬时被推翻");
                log.info("[{}] 观察期内再现, 已升级正常链路(累计 {} 次)",
                        agg.getFingerprint(), agg.getCount());
                return new Result(Outcome.DEDUPED, null, "观察期再现, 已升级", null, null);
            }
            // 其余 prev 状态(OPEN/FIXING/终态): 不拦截, 走正常链路 ——
            // 人工已关注的工单不能被观察态吞掉, 终态复现走既有复发逻辑(立即重推)
        }

        // ② 状态感知退避。试跑绕开: 否则验证时历史指纹全被挡下, 什么都看不到
        Decision d = dryRun ? new Decision(true, ResolveStatus.OPEN, 1, "试跑")
                : decide(prev);
        if (!d.push()) {
            if (!dryRun) {
                ledger.bump(agg.getFingerprint(), agg.getCount(), agg.getLastSeen());
                if (d.status() != null) {
                    ledger.markStatus(agg.getFingerprint(), d.status(), d.reason());
                }
            }
            log.info("[{}] 不推送({}), 仅累计 {} 次", agg.getFingerprint(), d.reason(), agg.getCount());
            return new Result(Outcome.DEDUPED, null, d.reason(), null, null);
        }

        // ③ 诊断预算闸门。刻意放在三道降噪门**之后**: 那三道是零成本的纯内存判定,
        // 先让它们筛掉噪声, 预算只花在真要建新工单的指纹上。若放在最前面,
        // 一整轮被豁免吃光的场景(实测连续 31 轮 100% 豁免)会把名额全部白占。
        // 顺延不是丢弃: 老指纹照涨计数(bump 对新指纹是 no-op), 新指纹下轮仍在回看窗口内
        // (lookback-minutes=480), 会重新聚合进来——除非它真的一次就不再出现, 那本来也不值得诊断。
        if (diagnoseBudget <= 0) {
            if (!dryRun) {
                ledger.bump(agg.getFingerprint(), agg.getCount(), agg.getLastSeen());
            }
            log.info("[{}] 诊断预算用尽, 顺延下轮{}: 仅累计 {} 次, 未建上下文/未调 LLM/未推卡片",
                    agg.getFingerprint(), dryRun ? "(试跑不计数)" : "", agg.getCount());
            return new Result(Outcome.DEFERRED, null, "诊断预算用尽, 顺延下轮", null, null);
        }

        String afNo = dryRun ? reportWriter.nextDryRunNo() : nextFreeAfNo();
        // 计量标识从指纹换成工单号: 任务级汇总日志要能和台账/报告对得上,
        // 而指纹是一长串哈希, 拿着它反查工单反而多一步
        TokenMeter.rename(afNo);
        CodeContext ctx = contextProvider.build(agg);
        // 模式匹配在上下文之后、LLM 之前: Map O(1) 查询零成本, 命中时历史结论
        // 注入 prompt 把"从零推理"收敛为"验证已知假设"(豁免/退避拦下的不会走到这, 不计入分母)
        Optional<Pattern> pattern = patternMatcher.match(agg);
        pattern.ifPresent(p -> log.info("[{}] 命中模式: {} · {} · 风险档 {}",
                agg.getFingerprint(), p.title(), p.label(), p.risk()));
        String patternKey = pattern.map(Pattern::key).orElse(null);
        Optional<LlmDiagnosis> diagnosis = llmClient.diagnose(agg, ctx, pattern);
        // 工单与卡片引用的真实落盘路径(与 ReportWriter 写入位置一致)
        String reportPath = reportWriter.reportDir(dryRun).resolve(afNo + ".md").toString();

        String card = cardBuilder.build(afNo, agg, ctx, diagnosis, reportPath, statusLine(d, dryRun));
        // 先落报告再推送: 推送是不可逆动作, 报告必须先存在,
        // 否则一旦后续环节抛异常, 群里会留下一张无据可查、也不进台账的孤卡片
        reportWriter.write(afNo, agg, ctx, diagnosis, card, dryRun);
        if (dryRun) {
            // 卡片仍构造但不发: 构造本身也是要验证的一环(模板/转义/长度截断)。
            // 试跑也跑补丁链路(全链路验证是试跑的存在意义), PatchFlow 内部把试跑
            // 强制停在"不碰远端"; 异常隔离在 tryPatch 里, 不会炸掉试跑结果本身
            PatchFlow.PatchFlowResult pr = tryPatch(afNo, agg, ctx, diagnosis, pattern, dryRun, patchBudget);
            log.info("[dry-run][{}] 完成: 诊断={} 报告={} 补丁={}", afNo,
                    diagnosis.isPresent() ? diagnosis.get().confidenceLabel() : "无", reportPath,
                    pr == null ? "(未进链路)" : pr.brief());
            return new Result(Outcome.DRY_RUN, reportPath, d.reason(), patternKey, pr);
        }
        boolean sent = cardSender.send(card);
        long nowSec = System.currentTimeMillis() / 1000;
        ledger.insert(afNo, agg, diagnosis, sent, reportPath,
                d.status(), d.pushCount(), nextRemindAt(d.pushCount(), nowSec));
        log.info("[{}] 完成: 第{}次提醒({}) 状态={} 诊断={} 推送={}", afNo, d.pushCount(), d.reason(),
                d.status(), diagnosis.isPresent() ? diagnosis.get().confidenceLabel() : "无", sent);
        // 补丁链路在卡片推送与台账落盘之后: 推送不可逆必须先发生; 补丁是增强交付,
        // 它的失败只降级交付物(报告里写明卡在哪一步), 不作废工单
        PatchFlow.PatchFlowResult patchResult = tryPatch(afNo, agg, ctx, diagnosis, pattern, dryRun, patchBudget);
        return new Result(Outcome.PUSHED, reportPath, d.reason(), patternKey, patchResult);
    }

    /**
     * 补丁链路入口(V2.2)。三重前置: 预算未尽 + shouldAttempt(配置开/白名单内/诊断具备资格)
     * + 仓库可解析(上下文实测路径优先, 缺失退配置映射; 都没有则 PatchFlow 返回 SKIPPED)。
     *
     * 仓库优先用 CodeContext 实测路径: CodeContextProvider 建上下文时已验证过存在与可读;
     * repos 配置映射是映本, 两者不一致时以实测为准。
     *
     * @return 未进链路或链路异常时返回 null——异常不拖垮工单, 只在报告/日志里留痕
     */
    private PatchFlow.PatchFlowResult tryPatch(String afNo, FingerprintAggregator.AggregatedError agg,
                                               CodeContext ctx, Optional<LlmDiagnosis> diagnosis,
                                               Optional<Pattern> pattern, boolean dryRun, int patchBudget) {
        String service = agg.getLast().getLogstore();
        if (patchBudget <= 0 || !patchFlow.shouldAttempt(service, diagnosis.isPresent(),
                diagnosis.map(LlmDiagnosis::patchReady).orElse(false))) {
            return null;
        }
        // 问题级分级(诊断阶段, 生成补丁之前): 决定自动交付 / 人工核对 / 仅告警。
        // 这是附加闸, 不替代下游 GradingDecider(diff 红线)与 ReviewPipeline(四门)。
        AutoFixTierClassifier.TierDecision tier =
                tierClassifier.classify(diagnosis.orElse(null), ctx, agg, pattern);
        log.info("[{}] 分级判定: {} · {} ({})", afNo, tier.tier(), tier.tier().label(), tier.reasonText());
        if (!dryRun) {
            ledger.updateTier(afNo, tier.tier().name());
        }
        // T3 仅告警: 连补丁都不生成(含试跑——安全/敏感问题不该产出任何补丁)
        if (!tier.patchAllowed()) {
            reportWriter.appendSection(afNo, dryRun, tierSection(tier, "仅告警: 不生成补丁"));
            return null;
        }
        // T2 人工核对: 真实轮不自动交付(人确认后走 patch-replay/patch-deliver);
        // 试跑是验证不是交付, 仍允许跑 dry-run 补丁链路以验证生成/审查段
        if (!tier.autoDeliver() && !dryRun) {
            reportWriter.appendSection(afNo, dryRun, tierSection(tier, "待人工确认: 不自动交付补丁"));
            return null;
        }
        String repoPath = ctx.getRepoPath() != null && !ctx.getRepoPath().isBlank()
                ? ctx.getRepoPath() : props.getRepos().get(service);
        try {
            // lineVerified 直接取上下文算好的客观值: 它是 PASSED 的必要条件之一,
            // 不能默认 true(那等于拆掉客观闸), 也不能在这里重算(与诊断用的基线会不一致)
            // 复现先行门硬闸: 仅真实轮的 T1 自动交付要求红→绿证据; 试跑/人工/T2/T3 不要求
            boolean requireRepro = !dryRun && tier.autoDeliver()
                    && props.getReproduction().isEnabled() && props.getReproduction().isRequiredForAuto();
            PatchFlow.PatchFlowResult r = patchFlow.run(afNo, service,
                    repoPath == null ? null : Path.of(repoPath),
                    diagnosis.get().getPatch(), pattern, diagnosis.get(), ctx.isLineVerified(), dryRun, requireRepro);
            // 试跑不写台账: 试跑 afNo 不在 fix_record 里, update 匹配 0 行虽无害但意图混乱
            if (!dryRun) {
                ledger.updatePatchInfo(afNo, r.mode(), r.branchName(), r.mrUrl(), r.reviewRounds());
            }
            return r;
        } catch (Exception ex) {
            log.error("[{}] 补丁链路异常(不阻断工单): {}", afNo, ex.getMessage(), ex);
            return null;
        }
    }

    /** 分级判定报告小节: 档位/路径/依据都进报告, 人必须能回答"为什么这条走这个路径" */
    private String tierSection(AutoFixTierClassifier.TierDecision tier, String action) {
        return "\n## 问题级分级判定(" + tier.tier() + ")\n\n"
                + "- 档位: " + tier.tier() + " (" + tier.tier().label() + ")\n"
                + "- 交付路径: " + tier.tier().path() + "\n"
                + "- 本次动作: " + action + "\n"
                + "- 判定依据: " + tier.reasonText() + "\n"
                + "- 说明: 分级是诊断阶段附加闸; T1 补丁仍须过 diff 红线(GradingDecider)与四门审查(ReviewPipeline),"
                + " T2 人工确认走 patch-replay/patch-deliver, T3 仅告警。\n";
    }

    /**
     * 状态机决策: 该不该推、推完是什么状态。
     *
     * 与"纯时间窗去重"的区别在于它读得懂人的结论:
     * 已解决/误报/不修的问题又出现 = 结论被推翻, 必须立刻重推(不看退避);
     * 有人在修(FIXING)的不催; 未修的按退避越推越疏, 而不是每 24h 刷一次。
     */
    Decision decide(Optional<FixRecordStore.FixRecord> prev) {
        long nowSec = System.currentTimeMillis() / 1000;
        if (prev.isEmpty()) {
            return new Decision(true, ResolveStatus.OPEN, 1, "新问题");
        }
        FixRecordStore.FixRecord p = prev.get();
        ResolveStatus st = p.status();
        int nextCount = p.pushCount() + 1;

        if (st.terminal()) {
            // 退避是为"已知未修"设计的, 不适用于"以为修好了 / 以为不用修":
            // 结论被推翻要马上让人知道, 等到退避到期才说就晚了
            return new Decision(true, ResolveStatus.RECURRED, nextCount, st + " 后复发");
        }
        if (st == ResolveStatus.FIXING) {
            return new Decision(false, null, p.pushCount(), "已标记处理中");
        }
        if (st == ResolveStatus.SILENT) {
            // 自动静默的猜测被推翻。不推也得把状态拉回 OPEN:
            // autoSilence 只处理 OPEN/RECURRED, 留在 SILENT 会让它永远卡在"待确认已解决",
            // 而它其实还在持续报错
            boolean due = nowSec >= p.nextRemindAt();
            return new Decision(due, ResolveStatus.OPEN, due ? nextCount : p.pushCount(),
                    due ? "静默期复现" : "静默期复现但退避未到");
        }
        // OPEN / RECURRED: 退避未到期就只累计
        if (nowSec < p.nextRemindAt()) {
            return new Decision(false, null, p.pushCount(), "退避中(已提醒 " + p.pushCount() + " 次)");
        }
        return new Decision(true, st, nextCount, "退避到期仍复现");
    }

    /** 卡片上的状态提示行; 首次推送不加(新卡片本来就是新问题, 多一行反而噪) */
    private String statusLine(Decision d, boolean dryRun) {
        if (dryRun) {
            return "🧪 试跑卡片(未入台账、未推群)";
        }
        if (d.status() == ResolveStatus.RECURRED) {
            return "⚠️ 复发: 此前已标记结束却又出现, 第 " + d.pushCount() + " 次提醒 · " + d.reason();
        }
        if (d.pushCount() > 1) {
            return "🔁 第 " + d.pushCount() + " 次提醒(仍未处理) · " + d.reason();
        }
        return null;
    }

    /**
     * 第 pushCount 次提醒之后, 下次允许提醒的时刻。
     * 序列用尽后固定用最后一个值(不回到第一个): 长期未修的问题应该越催越疏,
     * 而不是催到第五次突然又变密 —— 那样反而会把人训练成无视这个群。
     */
    long nextRemindAt(int pushCount, long nowSec) {
        return nowSec + backoffHours(pushCount) * 3600L;
    }

    int backoffHours(int pushCount) {
        int fallback = Math.max(1, props.getDedup().getRePushHours());
        String raw = props.getDedup().getRemindBackoffHours();
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        List<Integer> seq = new ArrayList<>();
        for (String part : raw.split(",")) {
            try {
                int h = Integer.parseInt(part.trim());
                if (h > 0) {
                    seq.add(h);
                }
            } catch (NumberFormatException ignored) {
                // 配置里写坏一个值不该让整条退避失效, 跳过继续解析其余的
            }
        }
        if (seq.isEmpty()) {
            return fallback;
        }
        int idx = Math.min(Math.max(pushCount - 1, 0), seq.size() - 1);
        return seq.get(idx);
    }

    /**
     * 命中豁免后的落账: 只累计, 不建上下文、不调 LLM、不发卡。
     *
     * 已推送过的老工单一并转 EXEMPTED, 否则它会一直躺在汇总卡的"待处理"里,
     * 而规则明明已经说了不治理。只改非终态: RESOLVED/IGNORED/WONTFIX 是已下过的结论,
     * FIXING 是有人在修, 都不该被一条豁免规则覆盖掉。
     *
     * 从未推送过的问题不占工单号、不写台账 —— 它的命中统计只留在 exemption 表里,
     * 否则台账会被一堆从未提醒过的"幽灵工单"灌满。
     */
    private void applyExemption(FingerprintAggregator.AggregatedError agg, ExemptionStore.Rule rule) {
        exemptions.recordHit(rule, agg.getCount());
        ledger.latestByFingerprint(agg.getFingerprint()).ifPresent(p -> {
            ledger.bump(agg.getFingerprint(), agg.getCount(), agg.getLastSeen());
            ResolveStatus st = p.status();
            if (st == ResolveStatus.OPEN || st == ResolveStatus.RECURRED || st == ResolveStatus.SILENT) {
                ledger.markStatus(agg.getFingerprint(), ResolveStatus.EXEMPTED,
                        "命中豁免规则 " + rule.label() + ": " + rule.reason());
            }
        });
    }

    /**
     * 观察态到期复查(每轮开头调用, 不依赖错误再现触发 —— 未再现的观察态才不会永远挂着)。
     *
     * 判定依据是 last_seen 与 created_at 的大小关系: 进观察态时 last_seen 必早于
     * created_at(事件时间 < 插入时刻), 观察期内的再现会经 bump 推高 last_seen。
     * 归零 → TRANSIENT 归档(不计有效 bug); 再现 → 升级 OPEN 从此走正常链路。
     */
    private Map<String, Integer> reviewDueObservations() {
        if (!transiency.enabled()) {
            return Map.of();
        }
        List<FixRecordStore.FixRecord> due = ledger.dueObservations(System.currentTimeMillis() / 1000);
        int upgraded = 0;
        int archived = 0;
        for (FixRecordStore.FixRecord rec : due) {
            if (transiency.recurredDuringObservation(rec)) {
                if (ledger.markStatusByAfNo(rec.afNo(), ResolveStatus.OPEN,
                        "观察期后仍持续, 疑似瞬时被推翻(自动升级)")) {
                    upgraded++;
                }
            } else if (ledger.markTransient(rec.afNo(),
                    "发版窗口瞬时错误(观察窗内归零, 自动归档)")) {
                archived++;
            }
        }
        if (!due.isEmpty()) {
            log.info("观察态复查: 到期 {} 条 → 升级 {} 条, 瞬时归档 {} 条", due.size(), upgraded, archived);
        }
        return due.isEmpty() ? Map.of() : Map.of("upgraded", upgraded, "transient", archived);
    }

    /**
     * 自动推进解决状态, 带三重安全门。
     *
     * 少一道门都可能把"还在报的问题"误判成已解决, 而这个误判是静默的 ——
     * 台账上写着 RESOLVED, 群里再没有卡片, 没人会去质疑。所以取向是宁可不动, 不可错动:
     *   ① 拉取没抛异常(能走到这里说明成立)
     *   ② 本轮确实拿到了事件 —— SLS 查询条件写错/授权失效时返回的是**空结果而不是异常**,
     *      没有这道门, 一次静默故障就能把整个台账刷成"已解决"
     *   ③ 非试跑(试跑不许改台账)
     *
     * 代价: 生产真的很安静、整轮 0 事件时, 静默判定顺延到下一个有事件的轮次。
     * 这个延迟可以接受, 误判成已解决不可以。
     */
    private Map<String, Integer> advanceResolveStatus(int eventCount) {
        if (!props.getStatus().isAutoDetectEnabled()) {
            return Map.of();
        }
        if (eventCount <= 0) {
            log.debug("本轮无事件, 跳过自动静默判定(无法区分'真没错误'与'拉取链路挂了')");
            return Map.of();
        }
        long nowSec = System.currentTimeMillis() / 1000;
        int silenced = ledger.autoSilence(nowSec - props.getStatus().getSilenceHours() * 3600L);
        int resolved = ledger.autoResolve(nowSec - props.getStatus().getAutoResolveDays() * 86400L);
        Map<String, Integer> out = new HashMap<>();
        if (silenced > 0) {
            out.put("autoSilenced", silenced);
        }
        if (resolved > 0) {
            out.put("autoResolved", resolved);
        }
        return out;
    }

    /**
     * 豁免占比告警。豁免最危险的失效方式不是"没豁免掉", 而是"悄悄吞掉了真问题",
     * 所以占比必须有个阈值把声音发出来, 而不是只在库里静静累计。
     *
     * 只算**未标 expected** 的规则。刻意豁免(如支付全链路不参与)天然会吞掉大部分事件,
     * 算进来的后果是这道闸从 2026-11-16 起每轮都打 100%——一个永远红着的告警最终会被忽略,
     * 而它本该拦下的是"某条新规则悄悄吞掉真 bug"。
     *
     * 但刻意豁免吃大头时仍打一条 INFO: 完全静默等于把这部分量变成黑洞,
     * 与告警要防的失效方式同构。降级不降可见性。
     *
     * @param exemptedEvents   本轮全部被豁免的事件数(含刻意)
     * @param unexpectedEvents 其中未标 expected 的部分, 告警只算这个
     */
    private void warnIfExemptionSwallowsTooMuch(int events, int exemptedEvents,
                                                int unexpectedEvents, Map<String, Integer> unexpectedByRule) {
        if (events <= 0 || exemptedEvents <= 0) {
            return;
        }
        int percent = (int) Math.round(unexpectedEvents * 100.0 / events);
        int threshold = props.getExempt().getAlertRatioPercent();
        if (percent >= threshold) {
            log.warn("本轮 {}% 的事件({}/{})被未标 expected 的豁免规则吞掉, 已超阈值 {}% —— "
                            + "请复核规则是否过宽, 或把已确认刻意不治理的标为 expected: {}",
                    percent, unexpectedEvents, events, threshold, unexpectedByRule);
            return;
        }
        int deliberate = exemptedEvents - unexpectedEvents;
        if (deliberate > 0) {
            log.info("本轮豁免 {} 个事件, 其中刻意豁免(expected) {} 个不计入告警; "
                            + "未背书豁免占比 {}%(阈值 {}%)",
                    exemptedEvents, deliberate, percent, threshold);
        }
    }

    /** 发号防重: 与台账已有 af_no 冲突就继续发下一个(af_no 是主键, 撞号会丢记录) */
    private String nextFreeAfNo() {
        String afNo = reportWriter.nextAfNo();
        for (int i = 0; i < 50 && ledger.exists(afNo); i++) {
            afNo = reportWriter.nextAfNo();
        }
        return afNo;
    }

    private long loadCursor(long defaultBackSec, long now) {
        try {
            Path state = Path.of(props.getWorkdir(), "state.json");
            if (Files.exists(state)) {
                Map<String, Object> m = mapper.readValue(state.toFile(), Map.class);
                Object v = m.get("lastPullTime");
                if (v instanceof Number n) {
                    return n.longValue();
                }
            }
        } catch (Exception ex) {
            log.warn("游标读取失败, 使用回看窗口: {}", ex.getMessage());
        }
        return now - defaultBackSec;
    }

    private void saveCursor(long toSec) {
        try {
            Path dir = Path.of(props.getWorkdir());
            Files.createDirectories(dir);
            Path state = dir.resolve("state.json");
            mapper.writeValue(state.toFile(), Map.of("lastPullTime", toSec));
        } catch (Exception ex) {
            log.error("游标保存失败: {}", ex.getMessage());
        }
    }
}
