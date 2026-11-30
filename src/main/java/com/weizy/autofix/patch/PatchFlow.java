package com.weizy.autofix.patch;

import com.weizy.autofix.card.DeliveryNotifier;
import com.weizy.autofix.config.AutoFixProperties;
import com.weizy.autofix.gitops.GitBranchOperator;
import com.weizy.autofix.gitops.MrPublisher;
import com.weizy.autofix.llm.LlmDiagnosis;
import com.weizy.autofix.ledger.FixRecordStore;
import com.weizy.autofix.ledger.Pattern;
import com.weizy.autofix.ledger.PatternCaseStore;
import com.weizy.autofix.pipeline.GradingDecider;
import com.weizy.autofix.review.ReproductionVerifier;
import com.weizy.autofix.review.ReviewPipeline;
import com.weizy.autofix.report.ReportWriter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

/**
 * V2.2 半自动闭环编排器: 把分级/生成/应用/审查/分支/MR/台账串成一条链。
 *
 * 编排放一个类(而不是塞进 AutoFixPipeline): 流水线的主职责是"信号->卡片->台账",
 * 补丁链路是它身后的重装部队——分钟级、带副作用(worktree/MR)、有独立的失败语义。
 * 混在 processOne 里会让 400 行的流水线膨胀成不可读的巨型方法。
 *
 * 全链异常隔离: 任何一步失败都不抛回流水线——工单(卡片+报告+台账)已经成立,
 * 补丁链路是增强交付, 它的失败只降级交付物(报告里写明卡在哪一步), 不作废工单。
 */
@Slf4j
@Component
public class PatchFlow {

    private final AutoFixProperties props;
    private final GradingDecider grading;
    private final PatchGenerator generator;
    private final PatchApplier applier;
    private final WorktreeManager worktrees;
    private final ReviewPipeline reviewPipeline;
    private final GitBranchOperator branches;
    private final MrPublisher mrPublisher;
    private final FixRecordStore ledger;
    private final PatternCaseStore cases;
    private final ReportWriter reportWriter;
    private final DeliveryNotifier notifier;
    private final PatchFormatFixer formatFixer;
    private final ReproductionVerifier reproduction;

    public PatchFlow(AutoFixProperties props, GradingDecider grading, PatchGenerator generator,
                     PatchApplier applier, WorktreeManager worktrees, ReviewPipeline reviewPipeline,
                     GitBranchOperator branches, MrPublisher mrPublisher,
                     FixRecordStore ledger, PatternCaseStore cases, ReportWriter reportWriter,
                     DeliveryNotifier notifier, PatchFormatFixer formatFixer,
                     ReproductionVerifier reproduction) {
        this.props = props;
        this.grading = grading;
        this.generator = generator;
        this.applier = applier;
        this.worktrees = worktrees;
        this.reviewPipeline = reviewPipeline;
        this.branches = branches;
        this.mrPublisher = mrPublisher;
        this.ledger = ledger;
        this.cases = cases;
        this.reportWriter = reportWriter;
        this.notifier = notifier;
        this.formatFixer = formatFixer;
        this.reproduction = reproduction;
    }

    /**
     * 是否应为本工单启动补丁链路——前置条件一次算完, 流水线只问一次:
     * 配置开着(dry-run/full) + 服务在灰度白名单内 + 诊断具备资格(patchReady)。
     * repoPath 为空的工单(仓库映射缺失)在 run() 内部再拦截(返回 SKIPPED 有原因)。
     */
    public boolean shouldAttempt(String service, boolean diagnosisPresent, boolean patchReady) {
        if (props.getPatch().off()) {
            return false;
        }
        List<String> include = props.getPatch().getIncludeServices();
        if (include != null && !include.isEmpty() && !include.contains(service)) {
            return false;
        }
        return diagnosisPresent && patchReady;
    }

    /**
     * 回放通道(T3)的准入判定: 与 shouldAttempt 同口径, 但**跳过灰度白名单**。
     *
     * include-services 管的是"哪些服务允许真实交付补丁"(建分支/提 MR 的范围),
     * 而回放是强制 dry-run 的验证动作(不推卡片/不建分支/不提 MR/不记案例),
     * 拿交付灰度的闸门去限制验证范围, 会把台账里最大的样本池(order-service 32 条)
     * 白白挡在外面。off 仍然一票否决: 那是"本工程根本不跑补丁链路"的总开关。
     */
    public boolean shouldReplay(boolean diagnosisPresent, boolean patchReady) {
        return !props.getPatch().off() && diagnosisPresent && patchReady;
    }

    /**
     * 执行补丁链路。模式三态: dry-run 走到审查为止(报告披露 gate 结果, 不碰远端);
     * full 走到 MR; off 时本方法不该被调到(shouldAttempt 已挡)。
     *
     * @param diagnosis    本次 LLM 诊断(审查的对照基准; 显式传参而非线程状态,
     *                     全局可变状态会把两条并发工单的基准串线)
     * @param lineVerified CodeContext.isLineVerified() 的原值——堆栈行号是否在选定 git
     *                     引用的方法体内落定(**客观**信号)。透传给 WorktreeContext 后
     *                     成为 ReviewPipeline 判 PASSED 的必要条件之一;
     *                     不能在这里重算或猜, 拿不到就传 false(宁可误拦不可误放)
     * @param pipelineDryRun 流水线试跑标记(与配置 dry-run 同效): push 是不可逆动作, 绕不开
     * @return outcome 供流水线 Result 与日报统计: PATCHED / MR_CREATED / MR_FALLBACK /
     *                 REVIEW_FAILED / REDLINE / INFRA_FAILED / ABORTED / SKIPPED
     */
    public PatchFlowResult run(String afNo, String service, Path repoPath,
                               String rawPatch, Optional<Pattern> pattern,
                               LlmDiagnosis diagnosis, boolean lineVerified, boolean pipelineDryRun) {
        return run(afNo, service, repoPath, rawPatch, pattern, diagnosis, lineVerified, pipelineDryRun, false);
    }

    /**
     * @param requireReproduction 复现先行门硬闸(仅 T1 自动交付路径传 true): 审查通过后还需
     *                            复现测试红→绿客观证据, 无证据则降级不交付。人工交付/回放/试跑传 false。
     */
    public PatchFlowResult run(String afNo, String service, Path repoPath,
                               String rawPatch, Optional<Pattern> pattern,
                               LlmDiagnosis diagnosis, boolean lineVerified, boolean pipelineDryRun,
                               boolean requireReproduction) {
        if (repoPath == null) {
            return done("SKIPPED", "仓库映射缺失(logstore " + service + " 无 repos 配置), 无法建 worktree");
        }
        // ① 分级(在生成之前: 红线根本不调 PatchGenerator, 方案决策 3)
        GradingDecider.Grade grade = grading.decide(rawPatch, pattern);
        if (grade.redline()) {
            // 红线原因写进报告: "为什么这条只出诊断"必须可回答, 否则半年后没人记得规则
            appendReport(afNo, pipelineDryRun, renderSection("补丁链路: 红线终止(REDLINE)", grade.reasons(), List.of()));
            return done("REDLINE", String.join("; ", grade.reasons()));
        }

        // ② 生成与预校验。失败先分两类:
        //    corrupt patch(补丁自身结构损坏) → 给一次格式重试(PatchFormatFixer);
        //    其余(没产出 patch / 不像 diff / 基线分叉) → 直接 ABORTED, 重试无意义。
        //    原注释"不重试——防 LLM 硬凑"的顾虑仍然成立, 但改由三道既有机制承担而不是
        //    靠"不重试": 重试产物重过 git apply --check、修好后仍要过 ④ 四 gate、
        //    prompt 是独立的"格式订正器"人设(明令只修格式不改语义)。详见 PatchFormatFixer。
        Optional<PatchGenerator.GeneratedPatch> generated = generator.generate(repoPath, rawPatch);
        if (generated.isEmpty()) {
            // 先存原始原因: tryFix 内部会重跑 generate, 而 lastAbortReason 是共享可变字段会被覆盖
            String originalReason = generator.lastAbortReason();
            generated = formatFixer.tryFix(repoPath, rawPatch, originalReason);
            String fixNote = formatFixer.lastAttemptNote();
            if (generated.isEmpty()) {
                appendReport(afNo, pipelineDryRun, renderSection("补丁链路: 生成终止(ABORTED)",
                        fixNote == null ? List.of(originalReason)
                                : List.of(originalReason, "已尝试格式修复但未救回 —— " + fixNote),
                        List.of()));
                return done("ABORTED", fixNote == null ? originalReason : originalReason + " | " + fixNote);
            }
            // 救回了也要在报告里留痕: 人要能看出这个补丁是"修过格式"的,
            // 否则模型的格式能力问题会被静默掩盖, 永远没人去治
            appendReport(afNo, pipelineDryRun, renderSection("补丁格式修复(已救回)",
                    List.of(fixNote == null ? "(无说明)" : fixNote), List.of()));
        }
        PatchGenerator.GeneratedPatch patch = generated.get();

        // ③ worktree + 应用(修复动作全部发生在隔离 worktree, 方案决策 7)
        // 路径带 afNo+runId 而不再按 service 派生: 同 service 的定时轮与手工回放
        // 并发时各用各的目录, 不会互删(2026-11-09 事故, 详见 WorktreeManager 类注释)
        Path worktree;
        try {
            worktree = worktrees.ensure(service, afNo, repoPath);
        } catch (Exception ex) {
            return done("ABORTED", "worktree 建立失败: " + ex.getMessage());
        }
        String applyErr = applier.apply(worktree, patch.text());
        if (applyErr != null) {
            worktrees.remove(worktree, repoPath);
            return done("ABORTED", "补丁应用失败: " + applyErr);
        }

        // ④ 多轮审查(gate 链 + 修订状态机)
        WorktreeContext ctx = new WorktreeContext(afNo, service, repoPath, worktree,
                patch.text(), diagnosis, lineVerified);
        ReviewPipeline.ReviewOutcome review = reviewPipeline.review(ctx,
                props.getPatch().getMaxReviewRounds(), props.getPatch().getMinGreenRounds());
        appendReport(afNo, pipelineDryRun, renderSection(
                "补丁审查(" + review.status() + ", " + review.rounds() + " 轮)",
                review.reason() == null ? List.of() : List.of(review.reason()),
                review.evidence()));
        if (!review.passed()) {
            worktrees.remove(worktree, repoPath);
            // INFRA_FAILED 不记 REJECTED: pattern_case 统计的是"这类补丁被门禁拒了"的成熟度
            // 信号(V2.3 AUTO 档门槛直接用它), 而环境故障时补丁从未被判定过,
            // 记进去等于让工具链的锅永久拉低该 pattern 的可信度
            if (review.status() != ReviewPipeline.ReviewStatus.INFRA_FAILED) {
                recordCase(pattern, afNo, patch, "REJECTED", pipelineDryRun);
            }
            return done(outcomeOf(review.status()), review.reason());
        }

        // ④.5 复现先行门(可信度硬闸): T1 自动交付必须有"复现测试红→绿"客观证据,
        // 把"补丁对症"从模型自评升级为测试证明。用审查最终补丁(review.patch(), 可能经修订)
        // 构造上下文, 保证红检撤销/还原与 worktree 实际状态一致。
        if (requireReproduction) {
            WorktreeContext reproCtx = new WorktreeContext(afNo, service, repoPath, worktree,
                    review.patch(), diagnosis, lineVerified);
            ReproductionVerifier.ReproductionResult repro = reproduction.verify(reproCtx);
            String verdict = repro.verified() ? "通过" : repro.infraFailed() ? "判据失效" : "未通过";
            appendReport(afNo, pipelineDryRun, renderSection("复现先行门(" + verdict + ")",
                    List.of(repro.detail()),
                    repro.testCode() == null ? List.of()
                            : List.of("复现测试 " + repro.testClass() + ":\n" + repro.testCode())));
            if (repro.infraFailed()) {
                worktrees.remove(worktree, repoPath);
                return done("INFRA_FAILED", "复现判据失效(无证据不放行): " + repro.detail());
            }
            if (!repro.verified()) {
                worktrees.remove(worktree, repoPath);
                return done("REPRO_FAILED", repro.detail());
            }
        }

        // ⑤ dry-run 模式到此为止: 分支/MR 是"碰远端"的分界线。
        // 流水线试跑(pipelineDryRun)同样停在这: push 是不可逆动作, 绝不进试跑;
        // 试跑验证的是生成/应用/审查这段可逆链路
        if (props.getPatch().dryRun() || pipelineDryRun) {
            worktrees.remove(worktree, repoPath);
            recordCase(pattern, afNo, patch, "STABLE", pipelineDryRun);
            return new PatchFlowResult("PATCHED", "SEMI", null, null,
                    review.rounds(), null, patch.radius() + "; 未建分支未提 MR(patch dry-run 或流水线试跑)");
        }

        // ⑥ full 模式: 双基准分支 + MR
        // merge worktree 同样走唯一路径: 它也是真实 worktree, 按 service 名派生一样会互踩
        String mergeWt = worktrees.newPath(service + "-merge", afNo, repoPath).toString();
        // 标题优先取模式标题, 缺失时退到诊断的一句话结论(见 diagnosisTitle)。
        // 不能只依赖模式: 模式命中是少数情况, 首次真实交付的 AF-20261109-335 就是"模式命中: 无"
        String title = pattern.map(Pattern::title).orElseGet(() -> diagnosisTitle(diagnosis));
        GitBranchOperator.PublishResult published = branches.publish(
                afNo, service, repoPath, worktree, mergeWt, title);
        String mrUrl = null;
        String outcome;
        String note = published.reason();
        if (published.branchesReady() && published.mergeBranch() != null) {
            MrPublisher.MrResult mr = mrPublisher.create(afNo, service, repoPath, published.mergeBranch(), title);
            mrUrl = mr.url();
            outcome = mr.outcome().equals("MR_CREATED") ? "MR_CREATED" : "MR_FALLBACK";
            if (!mr.outcome().equals("MR_CREATED") && note == null) {
                note = "MR 未创建(降级): " + mr.url();
            }
        } else if ("FALLBACK".equals(published.status())) {
            outcome = "MR_FALLBACK";
        } else {
            outcome = "ABORTED";
            if (note == null) {
                note = "分支发布失败";
            }
        }
        // full 模式保留 worktree(fix 分支提交在里面; 分支已推, worktree 留给人工复核补丁原文);
        // 失败路径则清理
        if ("ABORTED".equals(outcome)) {
            worktrees.remove(worktree, repoPath);
        } else {
            // 有意保留的两个 worktree 报备一下, 否则残留巡检会把它们当孤儿目录报 WARN
            worktrees.retain(worktree);
            worktrees.retain(Path.of(mergeWt));
        }
        recordCase(pattern, afNo, patch, "STABLE", pipelineDryRun);
        String branchName = published.mergeBranch() != null
                ? published.mergeBranch() : published.fixBranch();
        // 交付通知: 走到这里说明远端可能已经有了需要人接手的东西(分支/MR)。
        // **放在 PatchFlow 而不是两个调用方**: ⑥ 是远端产物诞生的唯一地点, 调度轮与
        // 人工交付两条路都经过这里, 谁也不可能漏推; 回放通道 pipelineDryRun=true 走不到 ⑥,
        // 天然不会推。是否真推由 DeliveryNotifier 按 outcome 判定(仅 MR_CREATED/MR_FALLBACK)。
        // 通知异常不影响返回值: 分支/MR 已在远端, outcome 必须如实反映交付结果
        notifier.notify(new DeliveryNotifier.Delivery(afNo, service, outcome, title, branchName,
                mrUrl, patch.radius(), review.rounds(), note,
                reportWriter.reportDir(pipelineDryRun).resolve(afNo + ".md").toString()));
        return new PatchFlowResult(outcome, "SEMI", branchName, mrUrl, review.rounds(), note, patch.radius());
    }

    /** 命中模式才记案例(成熟度是模式的属性; 未命中模式的修复无模式可归属) */
    private void recordCase(Optional<Pattern> pattern, String afNo,
                            PatchGenerator.GeneratedPatch patch, String outcome, boolean pipelineDryRun) {
        // 试跑不记: 成熟度只认真实修复, 试跑 afNo 连台账记录都没有
        if (pipelineDryRun) {
            return;
        }
        pattern.ifPresent(p -> cases.insert(p.key(), afNo, patch.radius(), outcome));
    }

    /**
     * 审查状态 -> 流水线 outcome。
     * 原先这里是一个两分支都返回 "REVIEW_FAILED" 的死三元, 审查阶段的 REDLINE 因此被吞成
     * REVIEW_FAILED——与分级阶段(① 步)返回的 "REDLINE" 不一致, 同一个语义两个 outcome,
     * 日报统计与台账检索都会漏。改成穷尽 switch: 将来加状态会编译不过, 而不是静默走 default。
     */
    private static String outcomeOf(ReviewPipeline.ReviewStatus status) {
        return switch (status) {
            case REDLINE -> "REDLINE";
            case INFRA_FAILED -> "INFRA_FAILED";
            // PASSED 到不了这里(调用点已被 !review.passed() 挡住); 列出只为穷尽 switch
            case REVIEW_FAILED, PASSED -> "REVIEW_FAILED";
        };
    }

    private PatchFlowResult done(String outcome, String note) {
        return new PatchFlowResult(outcome, null, null, null, 0, note, null);
    }

    private void appendReport(String afNo, boolean dryRun, String markdown) {
        reportWriter.appendSection(afNo, dryRun, markdown);
    }

    /**
     * MR / commit 标题的回退来源: 模式标题缺失时用诊断的一句话结论。
     *
     * 为什么必须有回退: 原来 title 只从 pattern 取, 而**模式命中是少数情况**。
     * 首次真实交付的 AF-20261109-335 就是"模式命中: 无", 于是 MR 标题退化成
     * `fix: AF-20261109-335 (AF-20261109-335)`(工单号出现两次)、commit 退化成
     * `fix: 自动修复 (AF-20261109-335)`——人工评审从标题上看不出这条改了什么,
     * 只能去翻报告。而半自动闭环里**人是最后一道闸**, 标题不可读等于给这道闸加成本。
     *
     * 取值口径与 CardBuilder 一致: summary 优先(prompt 里定义为"一句话结论, 30 字内"),
     * 缺失才退 rootCause(可能是长句, 所以还要截)。
     */
    static String diagnosisTitle(LlmDiagnosis d) {
        if (d == null) {
            return null;
        }
        String s = d.getSummary() != null && !d.getSummary().isBlank() ? d.getSummary() : d.getRootCause();
        if (s == null || s.isBlank()) {
            return null;
        }
        // 压成单行: 根因里带换行会让 commit subject 变成多行, git 只取首行作为标题
        s = s.strip().replaceAll("\\s+", " ");
        // 退到 rootCause 时可能是好几个句子, 只取首句; 不切逗号——
        // 中文根因常把类名与逗号写在一起, 切逗号容易把信息切没
        for (String sep : new String[]{"。", "；", ";"}) {
            int i = s.indexOf(sep);
            if (i > 0) {
                s = s.substring(0, i);
                break;
            }
        }
        // GitBranchOperator 还会再截到 60 字符(且不加省略号, 会把词切一半),
        // 这里先自己截并加省略号, 让人一眼看出"标题被截过"而不是"话说完了"
        return s.length() > 60 ? s.substring(0, 60) + "…" : s;
    }

    /** 报告小节渲染: 判定原因与证据链都进报告(方案验收: 全流程报告可回放) */
    private String renderSection(String title, List<String> reasons, List<String> evidence) {
        StringBuilder sb = new StringBuilder("\n## ").append(title).append("\n\n");
        if (!reasons.isEmpty()) {
            sb.append("- 判定: ").append(String.join("; ", reasons)).append('\n');
        }
        if (!evidence.isEmpty()) {
            sb.append("- 审查证据链:\n");
            for (String e : evidence) {
                sb.append("  - ").append(e).append('\n');
            }
        }
        if (reasons.isEmpty() && evidence.isEmpty()) {
            sb.append("- (无附加信息)\n");
        }
        return sb.toString();
    }

    /**
     * @param outcome     PATCHED / MR_CREATED / MR_FALLBACK / REVIEW_FAILED / REDLINE / ABORTED / SKIPPED
     * @param mode        台账 mode 列(SEMI; AUTO 档 V2.2 也记 SEMI——免审合入 V2.3 才有 AUTO)
     * @param branchName  merge/AF-xxx(优先)或 fix/AF-xxx
     * @param radius      变更半径摘要(文件数/行数)
     */
    public record PatchFlowResult(String outcome, String mode, String branchName, String mrUrl,
                                  int reviewRounds, String note, String radius) {

        public boolean attempted() {
            return !"SKIPPED".equals(outcome);
        }

        /** 日报/摘要用: 链路最终交付了什么 */
        public String brief() {
            return switch (outcome) {
                case "MR_CREATED" -> "MR 已挂 b_merge";
                case "MR_FALLBACK" -> "分支已推(MR 降级)";
                case "PATCHED" -> "补丁通过审查(dry-run)";
                case "REVIEW_FAILED" -> "审查未通过转人工";
                case "REPRO_FAILED" -> "复现门未通过(降级人工)";
                case "REDLINE" -> "红线终止(只出诊断)";
                case "ABORTED" -> "补丁链路终止";
                default -> note == null ? "跳过" : note;
            };
        }
    }
}
