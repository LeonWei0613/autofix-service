package com.weizy.autofix.ledger;

import java.nio.file.Path;
import java.util.List;

/**
 * 一条已知问题模式(声明态, 来自工程内 patterns/*.md)。
 *
 * pattern_key 与指纹锚点同口径: 异常类型 + "#" + 首业务帧 locationKey(类全名#方法),
 * 因此运行时匹配就是指纹查 Map, 不需要二次计算——发版改行号不影响匹配,
 * 但方法重命名/异常类型变更会使模式失效(与指纹同命运, 属预期行为)。
 *
 * 模板是给 LLM 验证用的历史结论, 不是照抄的答案(prompt 规定证据冲突时以证据为准)。
 *
 * @param verifyGates 该模式专属的审查 gate 集(V2.2 ReviewPipeline 消费; V2.1 只定义)
 */
public record Pattern(
        String key,
        String title,
        String problemType,
        String rootCauseTpl,
        String fixTpl,
        RiskLevel risk,
        List<String> verifyGates,
        boolean retired,
        Path source) {

    /** 模式风险档位: 决定 V2.2 分级判定的初始倾向, REDLINE 只出报告不进补丁流程 */
    public enum RiskLevel {REDLINE, SEMI, AUTO_CANDIDATE}

    /** 日志/日报短标签: problemType · 锚点简名 */
    public String label() {
        String anchor = key.contains("#") ? key.substring(key.indexOf('#') + 1) : key;
        String simple = anchor.substring(anchor.lastIndexOf('.') + 1);
        return problemType + " · " + simple;
    }
}
