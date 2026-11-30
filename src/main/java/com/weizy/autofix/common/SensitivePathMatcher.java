package com.weizy.autofix.common;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 敏感路径片段匹配(单一底线来源)。
 *
 * 为什么抽成共享工具: 硬编码底线清单原先只在 GradingDecider(补丁 diff 级)里有一份,
 * 而诊断阶段的 AutoFixTierClassifier(问题级)也要按同一份底线拦截资金/鉴权/安全链路。
 * 两处各写一份必然分叉——本工程已在 extractTables 上吃过"卡片列的表与豁免匹配的表对不上"
 * 的亏。底线只允许有一份, 两个消费方都委托这里。
 *
 * 硬编码底线**不可配置删除**(方案决策 2): 配置清单可扩不可缩, 底线永远生效。
 * 匹配按路径段(斜杠/点/下划线/连字符分隔)而非裸 substring: "expire" 不该命中 "pay",
 * 但 "PaymentService" 的段 "paymentservice" 应命中 "pay"。
 */
public final class SensitivePathMatcher {

    /**
     * 硬编码底线: 任何配置状态下都触发拦截。
     * 只守两类: ① 支付/资金流转; ② 鉴权/凭证/安全。
     * 领域名(patient/medical/prescribe 等)不再一刀切拦截——它们只是业务域, 不是 inherently 危险;
     * 复杂业务逻辑由 TierClassifier 的 category(CONTRACT/CONCURRENCY/BUSINESS)降 T2 处理。
     * 2026-11-30 策略调整: "定位明确+方案确定即直接修, 进入观测质量阶段"。
     */
    public static final List<String> HARDLINE = List.of(
            "pay", "refund", "price", "fee", "balance", "trade", "settle", "invoice",
            "auth", "login", "token", "credential", "secret", "password");

    private SensitivePathMatcher() {
    }

    /**
     * 返回首个命中标识(形如 {@code pay(硬编码底线) @ <path>}), 无命中返回 null。
     * 命中字符串格式与 GradingDecider 历史输出逐字一致, 保证既有报告/测试口径不变。
     *
     * @param paths    待检路径/锚点/位置(可以是文件路径, 也可以是 类全名#方法)
     * @param extraCsv 配置扩展清单(逗号分隔, 可空)
     */
    public static String firstHit(List<String> paths, String extraCsv) {
        if (paths == null || paths.isEmpty()) {
            return null;
        }
        List<String> extra = split(extraCsv);
        for (String p : paths) {
            if (p == null || p.isBlank()) {
                continue;
            }
            String lower = p.toLowerCase(Locale.ROOT);
            for (String frag : HARDLINE) {
                if (matchesFragment(lower, frag)) {
                    return frag + "(硬编码底线) @ " + p;
                }
            }
            for (String frag : extra) {
                if (matchesFragment(lower, frag)) {
                    return frag + "(配置清单) @ " + p;
                }
            }
        }
        return null;
    }

    /** 片段匹配按路径段而非裸 substring(避免 expire 误命中 pay) */
    static boolean matchesFragment(String lowerPath, String frag) {
        if (frag == null || frag.isBlank()) {
            return false;
        }
        String[] segments = lowerPath.split("[/._#-]");
        for (String seg : segments) {
            if (seg.contains(frag)) {
                return true;
            }
        }
        // 文件名本身没命中时, 完整路径驼峰转小写后也试一次(包名通常连写)
        return lowerPath.replace('/', '.').contains(frag + ".");
    }

    static List<String> split(String csv) {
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