package com.weizy.autofix.llm;

/**
 * LLM 调用阶段: token 计量的最小归因维度。
 *
 * 一条工单不是一次调用, 而是 1 + 2N-1 次(诊断 1 次, 每轮审查 1 次, 每轮修订 1 次)。
 * 只记总量看不出钱花在哪一段——修订轮的输入尤其贵, 每轮都要重发完整 diff + 诊断四要素
 * + 全部 findings, 这正是 T3 报告里 -637 四轮审查烧掉 1173s 的成本大头。
 * 有了分阶段计量, "minGreenRounds 从 2 改 1 到底省了多少"才第一次能被量化回答。
 */
public enum LlmStage {

    /** 根因诊断(AutoFixPipeline.processOne / PatchReplayService.doReplay) */
    DIAGNOSE("诊断"),

    /** 补丁自审四要素对照(DiffChecklistGate, 每轮一次) */
    REVIEW("审查"),

    /** 补丁修订(ReviewPipeline 修订轮, 输入含完整原 diff) */
    REVISE("修订"),

    /**
     * 补丁格式修复(PatchFormatFixer): 只订正 unified diff 的结构, 不改修复语义。
     * 单独一个 stage 而不并入 REVISE: 两者的 token 消耗与失败含义完全不同,
     * 混在一起就无法从计量里看出"模型连 diff 格式都写不对"这类信号。
     */
    FORMAT_FIX("格式修复"),

    /** 豁免工单定向复查(RecheckService): 判断历史问题当前是否仍在, 不产出补丁 */
    RECHECK("复查"),

    /** 复现测试生成(ReproductionVerifier): 写一个修复前红/修复后绿的 JUnit 测试 */
    REPRODUCE("复现"),

    /** 链路自检(/test/llm, 极短 prompt, 不计入任务) */
    PING("自检");

    private final String label;

    LlmStage(String label) {
        this.label = label;
    }

    /** 日志与报告里的短名 */
    public String label() {
        return label;
    }
}
