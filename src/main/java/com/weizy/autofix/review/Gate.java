package com.weizy.autofix.review;

import com.weizy.autofix.patch.WorktreeContext;

/**
 * 审查门禁统一契约(V2.2)。
 *
 * 实现类按链序: CompileGate -> UnitTestGate -> SecurityScanGate -> DiffChecklistGate
 * (便宜的机器判定在前, LLM 调用在最后——编译都过不了就没必要花 token 自审)。
 *
 * 一个 gate 只回答三件事: 过没过 / 是不是红线 / 发现了什么。
 * "发现"必须是可判定证据(编译错误行/失败的测试名/危险 API 命中行),
 * 空泛的"建议关注"不算 findings——那是多轮状态机的终止判据输入, 不接受噪音。
 */
public interface Gate {

    String name();

    GateResult run(WorktreeContext ctx);
}
