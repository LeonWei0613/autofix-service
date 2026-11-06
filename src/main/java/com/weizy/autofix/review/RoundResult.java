package com.weizy.autofix.review;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 单轮 gate 链汇总: 把各 gate 的结果压成"这轮整体如何"一个判定,
 * 供多轮状态机(ReviewPipeline)做推进/终止决策。
 *
 * @param results  gate 名 -> 结果(保持链序, 报告渲染按此顺序)
 */
public record RoundResult(Map<String, GateResult> results) {

    public static RoundResult of(List<String> names, List<GateResult> rs) {
        Map<String, GateResult> m = new LinkedHashMap<>();
        for (int i = 0; i < names.size(); i++) {
            m.put(names.get(i), rs.get(i));
        }
        return new RoundResult(m);
    }

    public boolean allPassed() {
        return results.values().stream().allMatch(GateResult::passed);
    }

    public boolean anyRedline() {
        return results.values().stream().anyMatch(GateResult::redline);
    }

    /** 本轮是否有 gate 判据失效(环境故障); 命中时 ReviewPipeline 立即终止不进修订轮 */
    public boolean anyInfra() {
        return results.values().stream().anyMatch(GateResult::infra);
    }

    /**
     * 首个 infra finding(终止理由用)。
     * 不取 allFindings().get(0): 同一轮里别的 gate 可能也失败了, 拿第一条会把
     * "审查环境故障"的理由写成某个真实编译错误, 又变成误导。
     */
    public String firstInfraFinding() {
        return results.values().stream()
                .filter(GateResult::infra)
                .filter(GateResult::hasFindings)
                .flatMap(r -> r.findings().stream())
                .findFirst()
                .orElse("审查环境故障(未记录细节)");
    }

    /** 本轮全部失败证据(fail/redline 的 findings; pass 的 note 不算——那是披露不是证据) */
    public List<String> allFindings() {
        List<String> out = new ArrayList<>();
        results.forEach((name, r) -> {
            if (!r.passed() && r.hasFindings()) {
                for (String f : r.findings()) {
                    out.add("[" + name + "] " + f);
                }
            }
        });
        return out;
    }

    /** 轮次摘要(报告用): 每个 gate 一行 ✓/✗/⛔/⚙ */
    public String summary() {
        StringBuilder sb = new StringBuilder();
        results.forEach((name, r) -> {
            if (sb.length() > 0) {
                sb.append(' ');
            }
            sb.append(name).append(symbol(r));
        });
        return sb.toString();
    }

    /**
     * 单个 gate 的展示符号(AdminController 的人工重验渲染共用)。
     * 抽成方法而不是两边各写一份三元: 符号语义漂了会让报告与接口对不上,
     * 而 ⚙(判据失效) 一旦漏画就退化成 ✗, 人又会去查补丁。
     */
    public static String symbol(GateResult r) {
        if (r.redline()) {
            return "⛔";
        }
        if (r.infra()) {
            return "⚙";
        }
        return r.passed() ? "✓" : "✗";
    }

    /**
     * 与上一轮比对是否有"新证据"(状态机终止判据的输入)。
     * 新证据 = 出现上轮没有的 finding 文本——同一句报错连续两轮 = 空转,
     * 修不掉就终止, 不能靠"再跑一遍"碰运气。
     */
    public boolean hasNewEvidence(RoundResult prev) {
        if (prev == null) {
            return !allFindings().isEmpty();
        }
        List<String> prevFindings = prev.allFindings();
        return allFindings().stream().anyMatch(f -> !prevFindings.contains(f));
    }
}
