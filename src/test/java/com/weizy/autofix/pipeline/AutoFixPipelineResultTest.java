package com.weizy.autofix.pipeline;

import com.weizy.autofix.patch.PatchFlow;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Result 便捷方法的哨兵语义: patchOutcome 永不返回 null。
 * switch on String 对 null 抛 NPE 且到不了 default——mode=off 时每条工单都踩,
 * 实测把 pushed/deduped/exempted 统计全部炸空。哨兵 NONE 是运行时安全边界。
 */
class AutoFixPipelineResultTest {

    @Test
    void patchOutcomeIsNeverNull() {
        AutoFixPipeline.Result r = new AutoFixPipeline.Result(
                AutoFixPipeline.Outcome.PUSHED, "/tmp/x.md", "新问题", null, null);
        assertEquals("NONE", r.patchOutcome());
    }

    @Test
    void patchOutcomeDelegatesToPatchResult() {
        PatchFlow.PatchFlowResult pr = new PatchFlow.PatchFlowResult(
                "MR_CREATED", "SEMI", "merge/AF-1", "http://mr", 3, null, "1 文件, +2 行");
        AutoFixPipeline.Result r = new AutoFixPipeline.Result(
                AutoFixPipeline.Outcome.PUSHED, "/tmp/x.md", "新问题", null, pr);
        assertEquals("MR_CREATED", r.patchOutcome());
    }
}
