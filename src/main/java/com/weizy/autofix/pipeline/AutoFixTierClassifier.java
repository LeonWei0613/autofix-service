package com.weizy.autofix.pipeline;

import com.weizy.autofix.common.SensitivePathMatcher;
import com.weizy.autofix.config.AutoFixProperties;
import com.weizy.autofix.context.CodeContext;
import com.weizy.autofix.ledger.Pattern;
import com.weizy.autofix.llm.LlmDiagnosis;
import com.weizy.autofix.patch.PatchGenerator;
import com.weizy.autofix.signal.FingerprintAggregator.AggregatedError;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * 问题级分级判定(诊断阶段, 生成补丁之前): 决定一条工单走哪条路径。
 *
 * <h2>三档</h2>
 * <ul>
 *   <li><b>T1_AUTO</b>(自动修复直接交付): 单点定位 + 防御性/逻辑缺陷 + 高置信 + 无敏感/跨服务信号。
 *       允许自动走完整补丁链路(建分支/提 MR), 但仍受 patch.mode/白名单/Grading 红线/ReviewPipeline 四门约束。</li>
 *   <li><b>T2_REVIEW</b>(人工核对后修复): 涉对端契约/业务语义/复杂逻辑/置信度不足。
 *       只推诊断报告+建议方案, 不自动交付; 人确认后走 patch-replay/patch-deliver 人工触发。</li>
 *   <li><b>T3_ALERT</b>(仅告警禁止自动修复): 敏感链路/公共模块/安全/数据迁移。
 *       连补丁都不生成, 只发告警卡片。</li>
 * </ul>
 *
 * <h2>与既有机制的关系(串联, 不替代)</h2>
 * 本分级器是**附加闸**, 不削弱任何现有安全门:
 * <ul>
 *   <li>{@link GradingDecider}: 补丁 diff 级红线(生成后)。T1 放行的问题, 其补丁仍要过 diff 红线。</li>
 *   <li>ReviewPipeline: confidence=high + lineVerified + 四门全绿才 PASSED。T1 不等于免审。</li>
 *   <li>ExemptionStore: 豁免在更上游(进 LLM 之前)就拦截, 根本到不了分级器。</li>
 *   <li>ResolveStatus: 生命周期状态机, 与 Tier(交付路径属性)正交; Tier 不改状态机。</li>
 * </ul>
 *
 * <h2>判定纪律</h2>
 * 默认拒绝: 凡不确定一律往低档压(宁可误降不可误放)。判定顺序最 restrictive 在前:
 * T3 硬停 → T2 降级 → T1 准入。任何一步命中即返回, 不再往下走。
 */
@Slf4j
@Component
public class AutoFixTierClassifier {

    /** 交付路径(与 Tier 一一对应, 供 pipeline 与报告消费) */
    public enum Tier {
        T1_AUTO("AUTO_DELIVER", "自动修复直接交付"),
        T2_REVIEW("DIAGNOSIS_ONLY", "人工核对后修复"),
        T3_ALERT("ALERT_ONLY", "仅告警禁止自动修复");

        private final String path;
        private final String label;

        Tier(String path, String label) {
            this.path = path;
            this.label = label;
        }

        public String path() {
            return path;
        }

        public String label() {
            return label;
        }
    }

    /**
     * @param tier    判定档位
     * @param reasons 判定依据(进报告: 人必须能知道"为什么这条走这个路径")
     */
    public record TierDecision(Tier tier, List<String> reasons) {

        /** 是否允许自动交付补丁链路(仅 T1)。T2 人工触发不受此限。 */
        public boolean autoDeliver() {
            return tier == Tier.T1_AUTO;
        }

        /** 是否允许生成补丁(T1/T2 可, T3 禁止)。T2 仅在试跑验证或人工触发时生成。 */
        public boolean patchAllowed() {
            return tier != Tier.T3_ALERT;
        }

        public String reasonText() {
            return String.join("; ", reasons);
        }
    }

    private final AutoFixProperties props;

    public AutoFixTierClassifier(AutoFixProperties props) {
        this.props = props;
    }

    /**
     * 对一条已诊断的工单分级。diagnosis 为空时保守返回 T2(无诊断无从自动修)。
     *
     * @param ctx 代码上下文(取仓库名/切片/行号校验信号)
     * @param agg 聚合错误(取调用链深度/锚点/位置/服务)
     */
    public TierDecision classify(LlmDiagnosis diagnosis, CodeContext ctx,
                                 AggregatedError agg, Optional<Pattern> pattern) {
        AutoFixProperties.Tier cfg = props.getTier();
        // 总开关关闭: 等价于不分级, 返回 T1 恢复原行为(凡 patchReady 都尝试补丁链路)
        if (!cfg.isEnabled()) {
            return new TierDecision(Tier.T1_AUTO, List.of("分级未启用(tier.enabled=false), 按原逻辑放行"));
        }
        if (diagnosis == null) {
            return new TierDecision(Tier.T2_REVIEW, List.of("无 LLM 诊断, 保守转人工"));
        }

        List<String> reasons = new ArrayList<>();
        String category = diagnosis.categoryLabel();
        String confidence = diagnosis.confidenceLabel();
        List<String> paths = scanPaths(ctx, agg);

        // ========== T3 硬停(连补丁都不生成) ==========
        // ① 模式风险档 REDLINE: 种子模式里资金/鉴权/凭证类已标 REDLINE
        if (pattern.isPresent() && pattern.get().risk() == Pattern.RiskLevel.REDLINE) {
            reasons.add("模式风险档 REDLINE: " + pattern.get().title());
            return new TierDecision(Tier.T3_ALERT, reasons);
        }
        // ② 敏感链路命中(资金/权限/安全包名/方法名): 与 GradingDecider 同一份硬编码底线
        String sensitive = SensitivePathMatcher.firstHit(paths, props.getGrading().getSensitivePackages());
        if (sensitive != null) {
            reasons.add("敏感链路命中(" + sensitive + "): 影响资金/权限/安全, 禁止自动修复");
            return new TierDecision(Tier.T3_ALERT, reasons);
        }
        // ③ 安全/数据迁移类别: 不可逆或安全敏感
        if (contains(cfg.getAlertCategories(), category)) {
            reasons.add("问题类别 " + category + " 属仅告警档(安全/数据迁移不可逆)");
            return new TierDecision(Tier.T3_ALERT, reasons);
        }
        // ④ 公共模块/配置中心/契约模块: 改动波及多下游, 影响范围不可评估
        String publicHit = publicModuleHit(paths, cfg.getPublicModuleMarkers());
        if (publicHit != null) {
            reasons.add("触碰公共模块/配置中心/契约模块(" + publicHit + "): 影响范围不可评估");
            return new TierDecision(Tier.T3_ALERT, reasons);
        }

        // ========== T2 降级(不自动交付, 人工核对) ==========
        // ⑤ 契约/并发/业务语义/未知类别: 本地无法独立判断正确行为
        if (contains(cfg.getReviewCategories(), category)) {
            reasons.add("问题类别 " + category + " 需人工核对(契约/并发/业务语义/未知)");
            return new TierDecision(Tier.T2_REVIEW, reasons);
        }
        // ⑥ 置信度不足: 低于 autoMinConfidence 一律 T2
        if (!confidenceMeets(confidence, cfg.getAutoMinConfidence())) {
            reasons.add("置信度 " + confidence + " 低于自动交付门槛 " + cfg.getAutoMinConfidence());
            return new TierDecision(Tier.T2_REVIEW, reasons);
        }
        // ⑦ 涉及远程调用契约: 调用链/代码切片命中 thrift/dubbo 等出口
        String remoteHit = remoteCallHit(ctx, agg, cfg.getRemoteCallMarkers());
        if (remoteHit != null) {
            reasons.add("涉及远程调用(" + remoteHit + "): 对端契约本地无法独立判断");
            return new TierDecision(Tier.T2_REVIEW, reasons);
        }
        // ⑧ 调用链过深: 多条件分支/复杂链路, 难以快速定位
        int depth = agg == null || agg.callChain() == null ? 0 : agg.callChain().size();
        if (depth > cfg.getMaxCallChainDepth()) {
            reasons.add("调用链深度 " + depth + " 超上限 " + cfg.getMaxCallChainDepth() + "(逻辑复杂)");
            return new TierDecision(Tier.T2_REVIEW, reasons);
        }
        // ⑨ 补丁半径预估超限: 诊断 patch 的文件数/行数超过 T1 预算
        String radiusHit = radiusHit(diagnosis.getPatch(), cfg);
        if (radiusHit != null) {
            reasons.add(radiusHit);
            return new TierDecision(Tier.T2_REVIEW, reasons);
        }

        // ========== T1 准入(自动修复直接交付) ==========
        // ⑩ 类别在白名单 + 高置信 + 上述降级信号全未命中
        if (contains(cfg.getAutoCategories(), category)) {
            reasons.add("类别 " + category + " + 置信度 " + confidence
                    + " + 单点定位且无敏感/跨服务信号, 允许自动交付(仍受 diff 红线与四门审查约束)");
            return new TierDecision(Tier.T1_AUTO, reasons);
        }
        // 默认拒绝: 类别不在自动白名单(也不在强制 T2/T3 清单)时保守转人工
        reasons.add("类别 " + category + " 不在自动交付白名单, 保守转人工");
        return new TierDecision(Tier.T2_REVIEW, reasons);
    }

    /** 待扫描的路径/锚点/位置集合: 敏感链路与公共模块判定共用 */
    private List<String> scanPaths(CodeContext ctx, AggregatedError agg) {
        List<String> paths = new ArrayList<>();
        if (agg != null) {
            if (agg.getLast() != null) {
                paths.add(agg.getLast().location());
                paths.add(agg.getLast().getLogstore());
            }
            paths.add(agg.anchorKey());
        }
        if (ctx != null) {
            paths.add(ctx.getRepoName());
            if (ctx.getSlices() != null) {
                ctx.getSlices().forEach(s -> paths.add(s.getFile()));
            }
        }
        return paths;
    }

    /** 公共模块/配置中心/契约模块命中: 返回命中片段, 无则 null */
    private String publicModuleHit(List<String> paths, String markersCsv) {
        List<String> markers = split(markersCsv);
        // 契约模块路径特征(-api/ -thrift/ .thrift)与 GradingDecider 的 diff 红线同口径
        markers.add("-api/");
        markers.add("-thrift/");
        markers.add(".thrift");
        for (String p : paths) {
            if (p == null || p.isBlank()) {
                continue;
            }
            String lower = p.toLowerCase(Locale.ROOT);
            for (String m : markers) {
                if (!m.isBlank() && lower.contains(m)) {
                    return m + " @ " + p;
                }
            }
        }
        return null;
    }

    /** 远程调用出口识别: 调用链帧 + 代码切片文本命中 thrift/dubbo 等片段 */
    private String remoteCallHit(CodeContext ctx, AggregatedError agg, String markersCsv) {
        List<String> markers = split(markersCsv);
        if (markers.isEmpty()) {
            return null;
        }
        List<String> texts = new ArrayList<>();
        if (agg != null && agg.callChain() != null) {
            texts.addAll(agg.callChain());
        }
        if (ctx != null && ctx.getSlices() != null) {
            ctx.getSlices().forEach(s -> texts.add(s.getCode()));
        }
        for (String t : texts) {
            if (t == null) {
                continue;
            }
            String lower = t.toLowerCase(Locale.ROOT);
            for (String m : markers) {
                if (!m.isBlank() && lower.contains(m)) {
                    return m;
                }
            }
        }
        return null;
    }

    /** 补丁半径预估: 用诊断 patch 的文件数/+行数对照 T1 预算(实际 diff 仍由 GradingDecider 复核) */
    private String radiusHit(String patch, AutoFixProperties.Tier cfg) {
        if (patch == null || patch.isBlank()) {
            return null;
        }
        int files = PatchGenerator.parseFiles(patch).size();
        int plus = PatchGenerator.countPlusLines(patch);
        if (files > cfg.getAutoMaxFiles()) {
            return "补丁预估文件数 " + files + " 超 T1 上限 " + cfg.getAutoMaxFiles();
        }
        if (plus > cfg.getAutoMaxLines()) {
            return "补丁预估行数 +" + plus + " 超 T1 上限 " + cfg.getAutoMaxLines();
        }
        return null;
    }

    /** 置信度达标: high>=medium>=low 序比较 */
    private boolean confidenceMeets(String actual, String min) {
        return rank(actual) >= rank(min);
    }

    private static int rank(String confidence) {
        if (confidence == null) {
            return 0;
        }
        return switch (confidence.toLowerCase(Locale.ROOT)) {
            case "high" -> 3;
            case "medium" -> 2;
            case "low" -> 1;
            default -> 0;
        };
    }

    private static boolean contains(String csv, String value) {
        return split(csv).contains(value.toLowerCase(Locale.ROOT));
    }

    private static List<String> split(String csv) {
        List<String> out = new ArrayList<>();
        if (csv == null || csv.isBlank()) {
            return out;
        }
        for (String part : csv.split(",")) {
            String p = part.strip().toLowerCase(Locale.ROOT);
            if (!p.isEmpty()) {
                out.add(p);
            }
        }
        return out;
    }
}