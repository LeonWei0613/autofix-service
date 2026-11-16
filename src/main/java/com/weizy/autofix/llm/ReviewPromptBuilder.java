package com.weizy.autofix.llm;

import com.weizy.autofix.config.AutoFixProperties;
import com.weizy.autofix.patch.WorktreeContext;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 补丁审查阶段的 prompt 组装(V2.2): 自审 checklist 与修订两类。
 *
 * 与 DiagnosisPromptBuilder 分开: 诊断是"分析问题"(开放式探索),
 * 审查是"裁定补丁"(封闭式核对)——system 人设与输出契约都不同,
 * 混用会让诊断模型的发散性污染审查的严格性。
 *
 * T3 回放暴露的三处契约错配在此修正(报告 5.1/5.2/5.3):
 * ① 诊断侧 anti_regression 定义的是"防扩散**策略**"(含"同类隐患还有哪些潜在点位"
 *   这类建议性散文), 审查侧却改称"防扩散**要求**"并问"是否已落实在 diff 里",
 *   把开放式建议变成不可满足的硬门禁(扫描全仓库找同类隐患每版都能挑出新毛病);
 * ② fix_definition 里混着"重新编译发布"这类运维动作, 审查问"diff 里有没有",
 *   而运维动作不可能出现在 diff 里;
 * ③ diff 截断本身被审查当成"证据不足", 而 system 铁律要求证据不足即否决——
 *   截断自己制造了否决理由。
 * 三处的共同病根是**没有划清"裁定基准的边界"**: 审查只该裁定"补丁是否忠于诊断
 * 且安全", 不该裁定"修复是否足够彻底"。
 */
@Component
public class ReviewPromptBuilder {

    public static final String REVIEW_SYSTEM_PROMPT = """
            你是严格的代码审查员, 审查一个自动生成的修复补丁。你的职责是裁定, 不是美化。

            铁律:
            1. 只对照给定事实(四要素诊断与补丁 diff)裁定, 不引入 diff 之外的新修改建议。
            2. findings 每条必须可定位(引用补丁文件/行内容/四要素字段), 拒绝空泛的"建议关注"。
            3. 证据不足时宁可 passed=false 也不放行; 但 passed=false 必须给出具体依据。
               **例外**: diff 因长度预算被截断是本工具的输入限制, 不是补丁的缺陷,
               不属于"证据不足"。禁止以"被截断/无法确认完整性/看不到后续内容"为由否决,
               只就已可见部分裁定。
            4. 只裁定"这个补丁是否忠于诊断且安全", **不裁定"这个修复是否足够彻底"**。
               诊断四要素中的运维动作与开放式建议不是本补丁的验收项(边界见用户消息)。
            5. 只输出一个 JSON 对象, 不输出任何解释性文字或 markdown 围栏。
            """;

    /**
     * 格式修复的 system 人设: **格式订正器**, 不是审查员也不是修复者。
     *
     * 与 REVIEW_SYSTEM_PROMPT 分开写的原因: 那个 prompt 的职责是"裁定内容对不对",
     * 这个是"把结构修好且内容一字不改"。混用同一人设, 模型会顺手"改进"补丁内容——
     * 而一个语义被改过的补丁会绕过所有针对原补丁的审查结论, 比一个应用失败的补丁危险得多。
     */
    public static final String FORMAT_FIX_SYSTEM_PROMPT = """
            你是 unified diff 格式订正器。你的唯一任务是把一个**格式损坏**的补丁修成
            git apply 能接受的形式, 并保持它要表达的代码改动一字不变。

            铁律:
            1. **只修格式, 不改语义**。不得增删任何一处代码改动, 不得改写 '+'/'-' 行的内容,
               不得替换文件路径, 不得"顺手优化"。你的输出与输入在"改了哪些代码"上必须完全等价。
            2. 允许且仅允许这些操作:
               - 给缺行首标记的行补上 ' '(上下文行) / '-'(删除行) / '+'(新增行);
               - 把裸空行改成"一个空格后什么都不写"——unified diff 里空行也是上下文行,
                 必须占一行且行首有空格, 少了这个空格 git 就报 corrupt patch;
               - 修正 @@ 头声明的行数使其与块内实际相符:
                 原块行数 = 上下文行数 + '-' 行数; 新块行数 = 上下文行数 + '+' 行数;
               - 补齐文件末尾缺失的换行。
            3. 禁止凭想象编造代码。若某 @@ 块尾缺上下文行, 只能从输入补丁里已有的行复制;
               无行可复制时按第 4 条放弃。
            4. 无法在"只改格式"的前提下修好时, 只输出:
               {"fixed": false, "reason": "简述缺什么"}
               **宁可放弃, 不可输出与输入语义不等价的补丁**。
            5. 输出: 只输出修好的完整 diff 本身, 不要 markdown 围栏、不要解释文字、不要前言后语。
            """;

    private final AutoFixProperties props;

    public ReviewPromptBuilder(AutoFixProperties props) {
        this.props = props;
    }

    /**
     * checklist 三问(对照四要素):
     * ①补丁是否只做了 fix_definition 中**代码改动**部分说的事(没夹带无关改动);
     * ②改动是否可能影响 impact_scope 之外的功能(半径越界);
     * ③补丁是否与 anti_regression 的策略**方向一致**(不要求策略已全部实现)。
     */
    public String buildChecklistPrompt(WorktreeContext ctx) {
        LlmDiagnosis d = ctx.diagnosis();
        StringBuilder sb = new StringBuilder();
        sb.append("## 待审补丁(unified diff)\n\n").append(diffBlock(ctx.patchText()));
        sb.append("\n## 该补丁对应的诊断结论(裁定基准)\n\n");
        sb.append("- 根因: ").append(orNa(d.getRootCause())).append('\n');
        sb.append("- 修复定义: ").append(orNa(d.getFixDefinition())).append('\n');
        sb.append("- 影响范围: ").append(orNa(d.getImpactScope())).append('\n');
        sb.append("- 防扩散策略(建议性): ").append(orNa(d.getAntiRegression())).append("\n\n");
        sb.append("""
                ## 裁定基准的边界(必读)

                上面四要素中, 只有"修复定义"里**描述代码改动**的部分是本补丁的验收项。
                以下内容一律**不得**作为 passed=false 的理由:

                - 运维/人工动作: 重新编译、发布、部署、重启、灰度、人工验证、执行回归测试。
                  这些不可能出现在 diff 里, 要求它们等于设置了一个永远不通过的门禁。
                - 防扩散策略中的开放式建议: "同类隐患还有哪些潜在点位"、全仓库扫描、
                  补充额外测试、后续加固。这些是写给人看的**后续待办**, 不是最小补丁的
                  实现内容; 未在本 diff 中实现不构成缺陷。
                - 被截断的 diff 内容(见铁律 3 的例外)。

                ## 审查任务

                对照上面的诊断结论裁定补丁, 依次回答:
                1. 补丁是否只做了"修复定义"中**代码改动**部分说的事? 有无夹带无关改动?
                2. 改动是否可能波及"影响范围"之外的功能?
                3. 补丁是否与"防扩散策略"的**方向一致**(有无明显背离, 例如策略要求收敛
                   而补丁反而扩大了改动面)? 只裁方向, 不裁"策略是否已全部实现"。

                输出 JSON(不要围栏):
                {"passed": true|false, "findings": ["可定位的具体发现, 无则空数组"], "confidence": "high|medium|low"}
                """);
        return sb.toString();
    }

    /**
     * 修订 prompt: 把上一轮失败的 gate 证据喂回去, 要求输出修订后的**完整** diff。
     * 完整而非增量——增量拼装是 PatchGenerator 明确禁止的"硬凑"路径。
     *
     * 截断时额外插入放弃修订的指引: 修订契约要求输出完整 diff, 而模型看不到完整原补丁时
     * 输出完整 diff 必然残缺。让它明确放弃(走 REVIEW_FAILED 转人工)比让它硬凑一个
     * 不可应用的 diff 更诚实——后者会在 apply 阶段失败, 浪费一轮 mvn 与 LLM 成本。
     */
    public String buildRevisePrompt(WorktreeContext ctx, List<String> findings) {
        String patchText = ctx.patchText() == null ? "" : ctx.patchText();
        boolean truncated = patchText.length() > diffBudget();
        StringBuilder sb = new StringBuilder();
        sb.append("## 原补丁(未通过自动审查)\n\n").append(diffBlock(patchText));
        sb.append("\n## 审查未通过的具体发现\n\n");
        int i = 1;
        for (String f : findings) {
            sb.append(i++).append(". ").append(f).append('\n');
        }
        if (truncated) {
            sb.append("""

                    ## 输入被截断(必读)

                    以上原补丁因长度预算被截断, 你看不到它的完整内容。而修订要求是输出
                    **完整**的 unified diff——在看不到完整原补丁的前提下强行输出, 必然产出
                    残缺或不可应用的补丁。因此:
                    除非上述发现只需改动你**已能看到**的那部分, 且你能据此重构出合法完整的
                    diff, 否则直接按下方第 3 条输出
                    {"revised": false, "reason": "补丁超出修订输入预算, 无法在不丢失内容的前提下修订"}
                    放弃修订。**宁可放弃, 不可输出残缺 diff。**
                    """);
        }
        sb.append("""

                ## 修订任务

                仅针对上述发现修订补丁。要求:
                1. 输出修订后的**完整** unified diff(不是增量片段; 保持 --- / +++ / @@ 格式, 路径带 a/ b/ 前缀)。
                2. 不得扩大改动范围; 不得修改发现之外的代码。
                   同样地, 不要为了满足"防扩散策略"里的开放式建议(全仓库扫描、补充额外测试)
                   而扩大改动——那些不是本补丁的验收项。
                3. 若发现本身不可修复(如涉及契约文件), 或原补丁被截断导致无法完整重构,
                   输出 JSON {"revised": false, "reason": "..."} 放弃修订。
                4. 只输出 diff 或 JSON 二选一, 无任何解释文字与围栏。
                """);
        return sb.toString();
    }

    /**
     * diff 代码块 + 截断声明。
     *
     * 声明写在代码块**之外**: 写在块内会被模型当成补丁内容, 反而污染审查对象。
     * 声明同时给出真实长度与预算, 让"截断"成为一个可核对的事实而不是一句托辞。
     */
    private String diffBlock(String patchText) {
        String text = patchText == null ? "" : patchText;
        int budget = diffBudget();
        boolean truncated = text.length() > budget;
        StringBuilder sb = new StringBuilder("```diff\n");
        sb.append(truncated ? text.substring(0, budget) : text);
        if (truncated) {
            sb.append("\n...(diff 共 ").append(text.length())
                    .append(" 字符, 超出预算 ").append(budget).append(", 已截断)");
        }
        sb.append("\n```\n");
        if (truncated) {
            sb.append("""

                    > **输入截断声明**: 以上 diff 因长度预算被截断, 这是本工具的输入限制,
                    > 不是补丁缺陷。按 system 铁律 3 的例外, 禁止以"被截断/无法确认完整性"
                    > 作为 passed=false 的理由; 请只就已可见部分裁定。
                    """);
        }
        return sb.toString();
    }

    /** 下限 1000: 预算配得过小会让 diff 只剩头部, 审查彻底失去意义 */
    private int diffBudget() {
        return Math.max(1000, props.getPatch().getReviewDiffChars());
    }

    /**
     * 格式修复的 user prompt: git 报错原文 + 完整补丁 + 病因对照。
     *
     * 与 buildRevisePrompt 同样遵守"截断即放弃": 修格式必须看到补丁全貌
     * (@@ 计数与行号都是全局的), 截断输入下强行输出只会产出另一个坏补丁。
     */
    public String buildFormatFixPrompt(String patch, String gitError) {
        String text = patch == null ? "" : patch;
        boolean truncated = text.length() > diffBudget();
        StringBuilder sb = new StringBuilder();
        sb.append("## git apply 的报错原文\n\n```\n")
                .append(gitError == null || gitError.isBlank() ? "(未提供)" : gitError)
                .append("\n```\n");
        sb.append("\n## 待修补丁(完整原文)\n\n").append(diffBlock(text));
        sb.append("""

                ## 病因对照(按报错定位)

                - `corrupt patch at line N`: 第 N 行有问题。三种常见成因, 按此顺序排查——
                  ① 该行是裸空行(行首缺一个空格); ② 该行缺行首 ' '/'-'/'+' 标记;
                  ③ @@ 头声明的行数与块内实际不符(N 常指向块尾, 真正病因在 @@ 行)。
                - `fragment ends unexpectedly` / `corrupt patch at end of file`:
                  块尾缺上下文行, 或文件末尾缺换行。
                - 行号 N 是**输入补丁自身的行号**(从 --- a/ 那行算第 1 行), 不是源文件行号。
                """);
        if (truncated) {
            sb.append("""

                    ## 输入被截断(必读)

                    以上补丁因长度预算被截断。修格式需要看到全貌——@@ 计数与行号都是全局的,
                    在看不全的前提下输出只会产出另一个坏补丁。因此直接输出:
                    {"fixed": false, "reason": "补丁超出格式修复输入预算, 无法在不丢失内容的前提下修复"}
                    """);
        }
        sb.append("\n请按 system 第 5 条输出。\n");
        return sb.toString();
    }

    private static String orNa(String s) {
        return s == null || s.isBlank() ? "(诊断未产出)" : s;
    }
}
