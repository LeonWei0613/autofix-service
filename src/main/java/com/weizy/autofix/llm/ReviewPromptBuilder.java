package com.weizy.autofix.llm;

import com.weizy.autofix.patch.WorktreeContext;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 补丁审查阶段的 prompt 组装(V2.2): 自审 checklist 与修订两类。
 *
 * 与 DiagnosisPromptBuilder 分开: 诊断是"分析问题"(开放式探索),
 * 审查是"裁定补丁"(封闭式核对)——system 人设与输出契约都不同,
 * 混用会让诊断模型的发散性污染审查的严格性。
 */
@Component
public class ReviewPromptBuilder {

    public static final String REVIEW_SYSTEM_PROMPT = """
            你是严格的代码审查员, 审查一个自动生成的修复补丁。你的职责是裁定, 不是美化。

            铁律:
            1. 只对照给定事实(四要素诊断与补丁 diff)裁定, 不引入 diff 之外的新修改建议。
            2. findings 每条必须可定位(引用补丁文件/行内容/四要素字段), 拒绝空泛的"建议关注"。
            3. 证据不足时宁可 passed=false 也不放行; 但 passed=false 必须给出具体依据。
            4. 只输出一个 JSON 对象, 不输出任何解释性文字或 markdown 围栏。
            """;

    /**
     * checklist 三问(对照四要素):
     * ①补丁是否只做了 fix_definition 说的事(没夹带无关改动);
     * ②改动是否可能影响 impact_scope 之外的功能(半径越界);
     * ③anti_regression 说的防扩散措施是否真的落实在 diff 里。
     */
    public String buildChecklistPrompt(WorktreeContext ctx) {
        LlmDiagnosis d = ctx.diagnosis();
        StringBuilder sb = new StringBuilder();
        sb.append("## 待审补丁(unified diff)\n\n```diff\n")
                .append(truncate(ctx.patchText(), 6000)).append("\n```\n\n");
        sb.append("## 该补丁对应的诊断结论(裁定基准)\n\n");
        sb.append("- 根因: ").append(orNa(d.getRootCause())).append('\n');
        sb.append("- 修复定义: ").append(orNa(d.getFixDefinition())).append('\n');
        sb.append("- 影响范围: ").append(orNa(d.getImpactScope())).append('\n');
        sb.append("- 防扩散要求: ").append(orNa(d.getAntiRegression())).append("\n\n");
        sb.append("""
                ## 审查任务

                对照上面的诊断结论裁定补丁, 依次回答:
                1. 补丁是否只做了"修复定义"说的事? 有无夹带无关改动?
                2. 改动是否可能波及"影响范围"之外的功能?
                3. "防扩散要求"中的措施是否已落实在 diff 里?

                输出 JSON(不要围栏):
                {"passed": true|false, "findings": ["可定位的具体发现, 无则空数组"], "confidence": "high|medium|low"}
                """);
        return sb.toString();
    }

    /**
     * 修订 prompt: 把上一轮失败的 gate 证据喂回去, 要求输出修订后的**完整** diff。
     * 完整而非增量——增量拼装是 PatchGenerator 明确禁止的"硬凑"路径。
     */
    public String buildRevisePrompt(WorktreeContext ctx, List<String> findings) {
        StringBuilder sb = new StringBuilder();
        sb.append("## 原补丁(未通过自动审查)\n\n```diff\n")
                .append(truncate(ctx.patchText(), 6000)).append("\n```\n\n");
        sb.append("## 审查未通过的具体发现\n\n");
        int i = 1;
        for (String f : findings) {
            sb.append(i++).append(". ").append(f).append('\n');
        }
        sb.append("""

                ## 修订任务

                仅针对上述发现修订补丁。要求:
                1. 输出修订后的**完整** unified diff(不是增量片段; 保持 --- / +++ / @@ 格式, 路径带 a/ b/ 前缀)。
                2. 不得扩大改动范围; 不得修改发现之外的代码。
                3. 若发现本身不可修复(如涉及契约文件), 输出 JSON {"revised": false, "reason": "..."} 放弃修订。
                4. 只输出 diff 或 JSON 二选一, 无任何解释文字与围栏。
                """);
        return sb.toString();
    }

    private static String orNa(String s) {
        return s == null || s.isBlank() ? "(诊断未产出)" : s;
    }

    private static String truncate(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max) + "\n...(已截断)";
    }
}
