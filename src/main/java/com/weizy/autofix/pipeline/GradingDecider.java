package com.weizy.autofix.pipeline;

import com.weizy.autofix.config.AutoFixProperties;
import com.weizy.autofix.ledger.Pattern;
import com.weizy.autofix.patch.PatchGenerator;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * 分级判定(V2.2, 方案决策 2): 判定对象是**补丁 diff 的性质**, 不是问题类型。
 *
 * 同一根因可对应安全修复(判空)或危险修复(改支付契约), 所以"这个问题危险"没有意义,
 * 有意义的是"这个改动危险"。三个维度按序评估:
 *   ① 模式风险等级(REDLINE 模式直接红线);
 *   ② diff 性质(DDL/契约文件/敏感包/半径超限);
 *   ③ 兜底: 上述都未命中时, AUTO_CANDIDATE 需同时满足模式声明 AUTO_CANDIDATE 且半径很小。
 *
 * 红线兜底清单**硬编码**在代码里而不依赖配置(方案决策 2 原文):
 * 配置可以被误改放开, 代码不能。敏感包清单在配置里可扩, 但硬编码底线永远生效。
 *
 * V2.2 阶段 AUTO_CANDIDATE 与 SEMI 走同一条流程(半自动, 人工点合入)——
 * 免审合入是 V2.3 的事; 分级先行是为了让台账从第一天就按三档记账, 后续口径不断档。
 */
@Slf4j
@Component
public class GradingDecider {

    private final AutoFixProperties props;

    public GradingDecider(AutoFixProperties props) {
        this.props = props;
    }

    /**
     * @param grade   REDLINE / SEMI / AUTO_CANDIDATE
     * @param reasons 判定依据(进报告: 人必须能知道"为什么这条被降级")
     */
    public record Grade(String grade, List<String> reasons) {

        public boolean redline() {
            return "REDLINE".equals(grade);
        }

        /** V2.2 语义: AUTO_CANDIDATE 暂按 SEMI 流程走(人工合入), 台账记 AUTO 档 */
        public boolean patchEligible() {
            return !redline();
        }
    }

    public Grade decide(String patchText, Optional<Pattern> pattern) {
        List<String> reasons = new ArrayList<>();

        // ① 模式风险等级: 种子模式里资金/鉴权/凭证类全部标了 REDLINE, 这里是它生效的地方
        if (pattern.isPresent() && pattern.get().risk() == Pattern.RiskLevel.REDLINE) {
            reasons.add("模式风险等级 REDLINE: " + pattern.get().title());
            return new Grade("REDLINE", reasons);
        }

        List<String> files = PatchGenerator.parseFiles(patchText);
        int plus = PatchGenerator.countPlusLines(patchText);

        // ② diff 性质逐项检查(便宜在前)
        for (String f : files) {
            String lower = f.toLowerCase(Locale.ROOT);
            if (lower.endsWith(".sql")) {
                reasons.add("补丁含 SQL 文件(数据修复/DDL 属红线, 只出诊断): " + f);
            }
            if (lower.endsWith(".thrift") || lower.contains("-api/")) {
                reasons.add("补丁触碰契约文件( thrift / *-api 模块, 改动影响跨服务消费方): " + f);
            }
            if (lower.endsWith("pom.xml") || lower.endsWith("build.gradle")) {
                reasons.add("补丁触碰构建文件(依赖变更影响全模块): " + f);
            }
            if (lower.contains("application") && lower.endsWith(".yml")) {
                reasons.add("补丁触碰应用配置(行为开关变更需人工评估): " + f);
            }
        }
        if (!reasons.isEmpty()) {
            return new Grade("REDLINE", reasons);
        }

        // 敏感包: 硬编码底线 + 配置清单(可扩不可缩)
        String hit = sensitiveHit(files);
        if (hit != null) {
            reasons.add("敏感包命中(" + hit + "): 宁可误降不可误放, 转人工");
            return new Grade("REDLINE", reasons);
        }

        // 半径: 文件数与行数双闸
        var grading = props.getGrading();
        if (files.size() > grading.getMaxDiffFiles()) {
            reasons.add("改动文件数 " + files.size() + " 超上限 " + grading.getMaxDiffFiles());
        }
        if (plus > grading.getMaxDiffLines()) {
            reasons.add("改动行数 +" + plus + " 超上限 " + grading.getMaxDiffLines());
        }
        if (!reasons.isEmpty()) {
            return new Grade("SEMI", reasons);
        }

        // ③ 半径干净时的档位: 模式声明 AUTO_CANDIDATE 才给 AUTO 档, 否则一律 SEMI
        if (pattern.isPresent() && pattern.get().risk() == Pattern.RiskLevel.AUTO_CANDIDATE) {
            return new Grade("AUTO_CANDIDATE", List.of("模式声明 AUTO_CANDIDATE 且半径在预算内"));
        }
        return new Grade("SEMI", List.of());
    }

    /** 敏感路径命中: 硬编码底线(不可配置删除) + grading.sensitive-packages(可扩) */
    private String sensitiveHit(List<String> files) {
        // 硬编码底线: 这些片段在任何配置状态下都触发红线(方案决策 2)
        List<String> hardline = List.of(
                "pay", "refund", "price", "fee", "balance", "trade", "settle", "invoice",
                "prescribe", "diagnosis", "recipe", "patient", "medical",
                "auth", "login", "token", "credential", "secret", "password",
                "transaction", "lock", "idempotent");
        List<String> extra = split(props.getGrading().getSensitivePackages());
        for (String f : files) {
            String lower = f.toLowerCase(Locale.ROOT);
            for (String frag : hardline) {
                if (matchesFragment(lower, frag)) {
                    return frag + "(硬编码底线) @ " + f;
                }
            }
            for (String frag : extra) {
                if (matchesFragment(lower, frag)) {
                    return frag + "(配置清单) @ " + f;
                }
            }
        }
        return null;
    }

    /**
     * 片段匹配按路径段(斜杠/点分隔)而非裸 substring: "expire" 不该命中 "pay" 的子串,
     * 但 "PaymentService.java" 的段 "paymentservice" 应命中 "pay"。
     */
    private boolean matchesFragment(String lowerPath, String frag) {
        if (frag.isBlank()) {
            return false;
        }
        String[] segments = lowerPath.split("[/._-]");
        for (String seg : segments) {
            if (seg.contains(frag)) {
                return true;
            }
        }
        // 文件名本身没命中时, 完整路径的驼峰转小写后也试一次(包名通常连写)
        return lowerPath.replace('/', '.').contains(frag + ".");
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
