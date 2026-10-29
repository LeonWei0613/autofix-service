package com.weizy.autofix.patch;

import com.weizy.autofix.llm.LlmDiagnosis;

import java.nio.file.Path;

/**
 * 补丁执行上下文: Gate 链、GitBranchOperator、报告渲染共用的最小载体。
 *
 * record 而非 @Data: 上下文是一次性值对象, 不需要可变性;
 * diagnosis 传原对象是因为 DiffChecklistGate(四要素自审)要读它, 拆字段传参会丢语义。
 *
 * @param afNo       工单号(分支名/commit trailer/MR 标题都要用)
 * @param service    logstore 名(worktree 目录名与 include-services 灰度判定)
 * @param repoPath   被治理仓库主工作副本路径(只读: fetch/远端操作在它上面做)
 * @param worktree   autofix 专用 worktree 路径(补丁应用与编译都发生在这里)
 * @param patchText  当前生效的补丁文本(审查修订后可能与初始不同)
 * @param diagnosis  LLM 诊断(四要素; 自审 gate 的对照基准)
 */
public record WorktreeContext(String afNo, String service, Path repoPath, Path worktree,
                              String patchText, LlmDiagnosis diagnosis) {
}
