package com.weizy.autofix.review;

import java.util.List;

/**
 * 单个 gate 的判定结果。
 *
 * 四种结局: passed(绿) / fail(黄, 可修复进下一轮) / redline(红, 立即终止转人工) /
 * infra(判据失效, 立即终止——但转的是工具链不是补丁)。
 * fail 与 redline 的区别是本质性的: fail 是"补丁不够好"(修订补丁可能救回来),
 * redline 是"补丁不该存在"(安全问题/越界改动, 修好也不许过)。
 *
 * infra 为何必须独立成态(2026-11-06 AF-20261106-425 回放实测教训):
 * 多模块仓库(chat_service/order_service/data-service)根目录没有 pom.xml,
 * CompileGate 在 worktree 根跑 mvn 必然得到 "there is no POM in this directory"。
 * 这个报错按 fail 喂进修订轮后造成双重损害: ① 环境问题改不出 diff, 白烧一轮 LLM;
 * ② ReviewPipeline 把"LLM 返回空"记成"发现不可自动修复", 把人引向补丁,
 * 而实际该修的是工具链。归因错误的代价是人工往错方向排查。
 *
 * @param findings 可判定证据(编译错误摘要/失败测试名/危险模式命中); 每条必须能被人工复核
 */
public record GateResult(boolean passed, boolean redline, boolean infra, List<String> findings) {

    public static GateResult pass() {
        return new GateResult(true, false, false, List.of());
    }

    /** 降级通过: 条件不具备(如无相关测试)但无负面证据, 记一条 note 供报告披露 */
    public static GateResult passWithNote(String note) {
        return new GateResult(true, false, false, List.of(note));
    }

    public static GateResult fail(List<String> findings) {
        return new GateResult(false, false, false, findings);
    }

    public static GateResult failOne(String finding) {
        return new GateResult(false, false, false, List.of(finding));
    }

    public static GateResult redline(String finding) {
        return new GateResult(false, true, false, List.of(finding));
    }

    /** 判据失效: 审查环境自身故障, 补丁好坏无从判定(不进修订轮——修订救不了环境) */
    public static GateResult infra(String finding) {
        return new GateResult(false, false, true, List.of(finding));
    }

    public boolean hasFindings() {
        return findings != null && !findings.isEmpty();
    }
}
