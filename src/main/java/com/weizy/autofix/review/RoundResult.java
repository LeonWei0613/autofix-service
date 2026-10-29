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

    /** 轮次摘要(报告用): 每个 gate 一行 ✓/✗/⛔ */
    public String summary() {
        StringBuilder sb = new StringBuilder();
        results.forEach((name, r) -> {
            if (sb.length() > 0) {
                sb.append(' ');
            }
            sb.append(name).append(r.redline() ? "⛔" : r.passed() ? "✓" : "✗");
        });
        return sb.toString();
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
