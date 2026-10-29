package com.weizy.autofix.review;

import java.util.List;

/**
 * 单个 gate 的判定结果。
 *
 * 三种结局: passed(绿) / fail(黄, 可修复进下一轮) / redline(红, 立即终止转人工)。
 * fail 与 redline 的区别是本质性的: fail 是"补丁不够好"(修订补丁可能救回来),
 * redline 是"补丁不该存在"(安全问题/越界改动, 修好也不许过)。
 *
 * @param findings 可判定证据(编译错误摘要/失败测试名/危险模式命中); 每条必须能被人工复核
 */
public record GateResult(boolean passed, boolean redline, List<String> findings) {

    public static GateResult pass() {
        return new GateResult(true, false, List.of());
    }

    /** 降级通过: 条件不具备(如无相关测试)但无负面证据, 记一条 note 供报告披露 */
    public static GateResult passWithNote(String note) {
        return new GateResult(true, false, List.of(note));
    }

    public static GateResult fail(List<String> findings) {
        return new GateResult(false, false, findings);
    }

    public static GateResult failOne(String finding) {
        return new GateResult(false, false, List.of(finding));
    }

    public static GateResult redline(String finding) {
        return new GateResult(false, true, List.of(finding));
    }

    public boolean hasFindings() {
        return findings != null && !findings.isEmpty();
    }
}
