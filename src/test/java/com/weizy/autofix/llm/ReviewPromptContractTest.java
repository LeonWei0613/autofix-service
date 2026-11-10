package com.weizy.autofix.llm;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.weizy.autofix.config.AutoFixProperties;
import com.weizy.autofix.patch.WorktreeContext;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * 审查 prompt 的契约测试: 钉死 T3 回放暴露的三处错配(报告 5.1/5.2/5.3)。
 *
 * 与 DiagnosisPromptContractTest 同一个思路——prompt 是"教材", 消费方是"考官",
 * 两端必须钉在一起: 教材里教给模型的输出示例本身必须能被考官解析, 教材里的裁定
 * 基准必须与诊断侧的字段语义一致, 否则再好的补丁也会被自己的审查否决。
 *
 * T3 实测 3 条走到审查的补丁**全部 REVIEW_FAILED**, 死因都不是补丁本身有错:
 * ① 审查把 anti_regression 的"策略"当"要求", 问"是否已落实在 diff 里",
 *   而策略里写的是"排查同类隐患还有哪些潜在点位"——开放式建议, 每版都能挑出新毛病;
 * ② 审查在 diff 里找 fix_definition 的"重新编译发布"——运维动作不可能出现在 diff 里;
 * ③ diff 被 6000 字硬截断, 审查 finding 直接写"被截断...证据不足",
 *   而 system 铁律要求"证据不足宁可 passed=false"——截断自己制造了否决理由。
 */
class ReviewPromptContractTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final String SMALL_DIFF =
            "--- a/src/main/java/com/x/order/OrderServiceImpl.java\n"
                    + "+++ b/src/main/java/com/x/order/OrderServiceImpl.java\n"
                    + "@@ -42,1 +42,3 @@\n"
                    + "-        BigDecimal amount = order.getCoupon().getAmount();\n"
                    + "+        Coupon coupon = order.getCoupon();\n"
                    + "+        BigDecimal amount = coupon == null ? BigDecimal.ZERO : coupon.getAmount();\n";

    // ==================== system 铁律 ====================

    @Test
    void systemPromptForbidsTruncationAsRejectionReason() {
        // T3 5.3 的核心: 铁律 3 原文"证据不足宁可 passed=false"必须带上截断例外,
        // 否则输入长度限制会被审查转译成补丁缺陷
        String sys = ReviewPromptBuilder.REVIEW_SYSTEM_PROMPT;
        assertTrue(sys.contains("不属于\"证据不足\""), "铁律 3 未声明截断不属于证据不足");
        assertTrue(sys.contains("禁止以\"被截断"), "铁律 3 未禁止以截断为由否决");
    }

    @Test
    void systemPromptSeparatesFaithfulnessFromThoroughness() {
        // T3 5.1/5.2 的共同病根: 审查越界裁定"修得够不够彻底"
        String sys = ReviewPromptBuilder.REVIEW_SYSTEM_PROMPT;
        assertTrue(sys.contains("是否忠于诊断且安全"), "铁律未界定审查职责");
        assertTrue(sys.contains("不裁定\"这个修复是否足够彻底\""), "铁律未排除彻底性裁定");
    }

    @Test
    void systemPromptStillDemandsBareJson() {
        // LlmClient.parseReview 靠"第一个 { 到最后一个 }"提取, 铁律必须继续禁止围栏
        assertTrue(ReviewPromptBuilder.REVIEW_SYSTEM_PROMPT.contains("不输出任何解释性文字或 markdown 围栏"));
    }

    // ==================== checklist: 裁定基准的边界 ====================

    @Test
    void checklistDropsTheWordRequirement() {
        // 诊断侧字段语义是"策略"(建议性), 审查侧改称"要求"就把它变成了硬门禁
        String p = builder().buildChecklistPrompt(ctx(SMALL_DIFF));
        assertFalse(p.contains("防扩散要求"), "\"防扩散要求\"是 T3 5.1 的错配术语, 不得复现");
        assertTrue(p.contains("防扩散策略(建议性)"), "四要素标签未标注建议性");
    }

    @Test
    void checklistDeclaresVerdictBoundaryWithThreeExemptions() {
        String p = builder().buildChecklistPrompt(ctx(SMALL_DIFF));
        assertTrue(p.contains("裁定基准的边界"), "缺少独立的裁定边界段");
        // 豁免一: 运维/人工动作(fix_definition 里混着"重新编译发布")
        assertTrue(p.contains("重新编译"), "未豁免运维动作");
        assertTrue(p.contains("不可能出现在 diff 里"), "未说明运维动作为何必须豁免");
        // 豁免二: 防扩散策略里的开放式建议
        assertTrue(p.contains("同类隐患"), "未豁免开放式建议");
        assertTrue(p.contains("不构成缺陷"), "未明确开放式建议未实现不算缺陷");
        // 豁免三: 被截断的 diff
        assertTrue(p.contains("被截断的 diff 内容"), "未豁免截断内容");
    }

    @Test
    void checklistThirdQuestionJudgesDirectionOnly() {
        // 第 3 问从"措施是否已落实在 diff 里"改为"方向是否一致"——可判定 vs 不可判定
        String p = builder().buildChecklistPrompt(ctx(SMALL_DIFF));
        assertTrue(p.contains("方向一致"), "第 3 问未改为方向裁定");
        assertTrue(p.contains("不裁\"策略是否已全部实现\""), "第 3 问未排除完备性裁定");
    }

    @Test
    void checklistShowsDiagnosisVerbatimAndLetsBoundaryExplainIt() {
        // 修法是"照实展示原文 + 边界段说明怎么裁", 不是靠删改诊断内容规避;
        // 否则报告会丢失诊断信息, 人也无法复核审查为何放行
        String p = builder().buildChecklistPrompt(ctx(SMALL_DIFF));
        assertTrue(p.contains("修改后重新编译并发布"), "fix_definition 原文未照实展示");
        assertTrue(p.contains("排查同类隐患还有哪些潜在点位"), "anti_regression 原文未照实展示");
    }

    @Test
    void checklistJsonExampleIsParsableByLlmReview() {
        // 教材 ↔ 考官: prompt 给的输出示例填上候选值后必须能被 LlmReview 解析,
        // 且三个字段都真的被读到(LlmReview 上有 @JsonIgnoreProperties(ignoreUnknown=true),
        // 字段名写错不会抛异常, 只会静默变成默认值——所以必须逐字段断言取值)
        String p = builder().buildChecklistPrompt(ctx(SMALL_DIFF));
        String example = lineStartingWith(p, "{\"passed\"");
        String filled = example.replace("true|false", "true").replace("\"high|medium|low\"", "\"high\"");
        try {
            LlmReview r = MAPPER.readValue(filled, LlmReview.class);
            assertTrue(r.isPassed(), "示例的 passed 字段名与 LlmReview 不一致");
            assertEquals(1, r.getFindings().size(), "示例的 findings 字段名与 LlmReview 不一致");
            assertEquals("high", r.confidenceLabel(), "示例的 confidence 字段名与 LlmReview 不一致");
            assertTrue(r.valid());
        } catch (Exception ex) {
            fail("checklist prompt 教给模型的 JSON 示例本身不合法: " + ex.getMessage());
        }
    }

    // ==================== diff 预算与截断 ====================

    @Test
    void defaultBudgetNoLongerTruncatesT3ScaleDiff() {
        // T3 -637 的 diff 带新增测试文件, 规模在 8000 字量级, 旧硬编码 6000 必截断
        assertEquals(12000, new AutoFixProperties().getPatch().getReviewDiffChars(), "默认预算被改动");
        String diff = bigDiff(8000);
        String p = builder().buildChecklistPrompt(ctx(diff));
        assertFalse(p.contains("已截断"), "8000 字 diff 在默认预算下仍被截断");
        assertTrue(p.contains(diff.substring(diff.length() - 20)), "diff 尾部丢失, 审查看不到完整改动");
    }

    @Test
    void oversizedDiffTriggersDeclarationOutsideCodeFence() {
        // 声明必须写在围栏之外: 写在块内会被模型当成补丁内容, 反而污染审查对象
        String p = builder().buildChecklistPrompt(ctx(bigDiff(20000)));
        int fenceClose = p.indexOf("\n```\n");
        int decl = p.indexOf("输入截断声明");
        assertTrue(fenceClose > 0, "diff 代码块未闭合");
        assertTrue(decl > fenceClose, "截断声明写进了代码块内, 会被当成补丁内容");
    }

    @Test
    void truncationDeclarationStatesRealLengthAndBudget() {
        // 给出真实长度与预算, 让"截断"成为可核对的事实而不是一句托辞
        String diff = bigDiff(20000);
        String p = builder().buildChecklistPrompt(ctx(diff));
        assertTrue(p.contains("diff 共 " + diff.length() + " 字符"), "未给出真实长度");
        assertTrue(p.contains("超出预算 12000"), "未给出预算值");
    }

    @Test
    void diffBudgetIsClampedToFloor() {
        // 下限 1000: 预算配得过小会让 diff 只剩头部, 审查彻底失去意义
        String p = builder(100).buildChecklistPrompt(ctx(bigDiff(6000)));
        assertTrue(p.contains("超出预算 1000, 已截断"), "预算下限 1000 未生效");
        assertTrue(p.contains("filler-00010"), "clamp 后保留的内容过少");
        assertFalse(p.contains("filler-00200"), "clamp 未生效, 全文都放进来了");
    }

    @Test
    void budgetIsConfigurablePerEnvironment() {
        // 旋钮要真能调大: 同一条 20000 字 diff, 配 30000 就不该再截断
        String diff = bigDiff(20000);
        assertTrue(builder().buildChecklistPrompt(ctx(diff)).contains("已截断"));
        assertFalse(builder(30000).buildChecklistPrompt(ctx(diff)).contains("已截断"),
                "review-diff-chars 配大后仍截断, 旋钮失效");
    }

    // ==================== revise: 截断时宁可放弃 ====================

    @Test
    void reviseInsertsGiveUpGuidanceOnlyWhenTruncated() {
        // 修订契约要求输出"完整 diff", 模型看不到完整原补丁时必然残缺——
        // 明确放弃(转人工)比硬凑一个 apply 不上的 diff 更诚实, 后者白烧一轮 mvn
        String truncated = builder().buildRevisePrompt(ctx(bigDiff(20000)), java.util.List.of("错误A"));
        assertTrue(truncated.contains("宁可放弃, 不可输出残缺 diff"), "截断时未给出放弃指引");
        assertTrue(truncated.contains("你看不到它的完整内容"), "未向模型说明输入不完整");

        String whole = builder().buildRevisePrompt(ctx(SMALL_DIFF), java.util.List.of("错误A"));
        assertFalse(whole.contains("宁可放弃"), "未截断时不该劝模型放弃修订");
    }

    @Test
    void reviseGiveUpJsonMatchesLlmClientParsingContract() {
        // LlmClient.revisePatch 的放弃判定是 startsWith("{") && contains("\"revised\"")
        // && !path("revised").asBoolean(true); prompt 教的格式必须正好落进这个分支,
        // 否则 JSON 会被当成 diff 返回, 再到 looksLikeDiff 处失败
        String p = builder().buildRevisePrompt(ctx(bigDiff(20000)), java.util.List.of("错误A"));
        String json = firstMatch(p, "\\{\"revised\": false, \"reason\": \"[^\"]+\"\\}");
        assertTrue(json.startsWith("{"));
        assertTrue(json.contains("\"revised\""));
        try {
            assertFalse(MAPPER.readTree(json).path("revised").asBoolean(true),
                    "放弃标记解析后不是 false, LlmClient 会把它当成修订成功");
            assertTrue(MAPPER.readTree(json).path("reason").asText().length() > 5,
                    "放弃时未给出可进报告的 reason");
        } catch (Exception ex) {
            fail("revise prompt 教的放弃 JSON 不合法: " + ex.getMessage());
        }
    }

    @Test
    void reviseStillDemandsCompleteDiffNotIncrement() {
        // 增量拼装是 PatchGenerator 明确禁止的"硬凑"路径, 修订契约不能松
        String p = builder().buildRevisePrompt(ctx(SMALL_DIFF), java.util.List.of("错误A"));
        assertTrue(p.contains("**完整** unified diff"), "未要求输出完整 diff");
        assertTrue(p.contains("不是增量片段"), "未排除增量片段");
    }

    @Test
    void reviseForbidsScopeCreepForOpenEndedAdvice() {
        // 修订轮同样会被"防扩散策略"带偏: 为满足开放式建议而扩大改动面
        String p = builder().buildRevisePrompt(ctx(SMALL_DIFF), java.util.List.of("错误A"));
        assertTrue(p.contains("不得扩大改动范围"), "未禁止扩大改动");
        assertTrue(p.contains("不要为了满足\"防扩散策略\"里的开放式建议"), "未禁止为开放式建议扩大改动");
        assertTrue(p.contains("若发现本身不可修复"), "未保留原有的不可修复放弃出口");
    }

    // ==================== fixture ====================

    private static ReviewPromptBuilder builder() {
        return new ReviewPromptBuilder(new AutoFixProperties());
    }

    private static ReviewPromptBuilder builder(int reviewDiffChars) {
        AutoFixProperties props = new AutoFixProperties();
        props.getPatch().setReviewDiffChars(reviewDiffChars);
        return new ReviewPromptBuilder(props);
    }

    /**
     * 诊断 fixture 刻意照 T3 的真实形态造: fix_definition 里混着运维动作,
     * anti_regression 是开放式建议——这正是三处错配的靶子, 换成"干净"的诊断
     * 会让上面那些边界断言全部失去意义。
     */
    private static WorktreeContext ctx(String patchText) {
        LlmDiagnosis d = new LlmDiagnosis();
        d.setRootCause("OrderServiceImpl#refund 未判空, order.getCoupon() 为 null 时抛 NPE");
        d.setFixDefinition("在 refund 中对 coupon 判空后取金额; 修改后重新编译并发布 cloudonlineapi");
        d.setImpactScope("退款接口 /api/order/refund, 影响优惠券订单退款金额");
        d.setAntiRegression("排查同类隐患还有哪些潜在点位, 建议全仓库扫描 getCoupon 调用并补充单元测试");
        d.setConfidence("high");
        // lineVerified 不参与 prompt 拼装(它只在 ReviewPipeline 的 PASSED 判定里用),
        // 本文件只关心上下文里的四要素与 diff 如何进 prompt, 传 true 不影响任何断言
        return new WorktreeContext("AF-T3-637", "cloudonlineapi",
                Path.of("/repo"), Path.of("/wt"), patchText, d, true);
    }

    /** 带唯一行号的填充 diff: 便于断言"截断到哪一行", 而不是只看长度 */
    private static String bigDiff(int chars) {
        StringBuilder sb = new StringBuilder(
                "--- a/src/main/java/com/x/order/OrderServiceImpl.java\n"
                        + "+++ b/src/main/java/com/x/order/OrderServiceImpl.java\n"
                        + "@@ -1,1 +1,1 @@\n");
        int n = 0;
        while (sb.length() < chars) {
            sb.append("+// filler-").append(String.format("%05d", n++)).append(" 占位行\n");
        }
        return sb.toString();
    }

    private static String lineStartingWith(String text, String prefix) {
        for (String line : text.split("\n", -1)) {
            if (line.trim().startsWith(prefix)) {
                return line.trim();
            }
        }
        return fail("prompt 中未找到以 " + prefix + " 开头的输出示例行");
    }

    private static String firstMatch(String text, String regex) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile(regex).matcher(text);
        if (m.find()) {
            return m.group();
        }
        return fail("prompt 中未找到匹配 " + regex + " 的片段");
    }
}
