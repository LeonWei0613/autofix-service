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
 * @param lineVerified 堆栈行号是否在选定 git 引用的方法体范围内落定
 *                     (CodeContextProvider 算出的**客观**结论)。它是 PASSED 的必要条件之一:
 *                     诊断置信度是模型自报的(prompt 原文「依据证据充分度自评」),
 *                     2026-11-09 实测同一份证据下换模型就从 medium 变 high、基线从陈旧换成最新
 *                     反而从 high 变 medium——单靠它守不住 PASSED 门槛。
 *                     本字段由行号证据算出, 不受模型影响。
 */
public record WorktreeContext(String afNo, String service, Path repoPath, Path worktree,
                              String patchText, LlmDiagnosis diagnosis, boolean lineVerified) {
}
