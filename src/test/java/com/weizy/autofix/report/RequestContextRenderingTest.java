package com.weizy.autofix.report;

import com.weizy.autofix.config.AutoFixProperties;
import com.weizy.autofix.context.CodeContext;
import com.weizy.autofix.llm.DiagnosisPromptBuilder;
import com.weizy.autofix.signal.ErrorEvent;
import com.weizy.autofix.signal.FingerprintAggregator;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 「同请求上下文」在 prompt 与报告两侧的渲染契约。
 *
 * 为什么两侧都要测: prompt 决定 LLM 看到什么, 报告决定**人能核对什么**。
 * 只测 prompt 的话, 一个"LLM 看到了入参但报告里查无此证据"的实现会通过——
 * 而那种情况下人无法发现诊断与事实矛盾(AF-20261109-335 正是这样一路过完四道 gate 的)。
 */
class RequestContextRenderingTest {

    private static final String LOG_ID = "00044-172.16.1.249_0cb0db6c-2938-4aa0-af12-d99230d01ff6";
    /** AF-20261109-335 的真实入参: 空 orderId 才是根因, 而 ERROR 行里完全看不到它 */
    private static final String EMPTY_PARAM = "{\"orderId\":[\"\"]}";

    private final DiagnosisPromptBuilder prompts = new DiagnosisPromptBuilder();
    private final ReportWriter reports = new ReportWriter(new AutoFixProperties());

    private static FingerprintAggregator.AggregatedError agg() {
        List<String> frames = new ArrayList<>();
        frames.add("com.x.DoctorController.printMedicalRecord(DoctorController.java:352)");
        // ErrorEvent 只有 @Builder 构造路径; 集合字段必须显式给, 漏 set 得到 null 会让 callChain() NPE
        ErrorEvent e = ErrorEvent.builder()
                .logstore("cloudonlineapi")
                .exceptionType("java.lang.NumberFormatException")
                .exceptionMsg("For input string: \"\"")
                .file("DoctorController.java")
                .line(352)
                .logId(LOG_ID)
                .businessFrames(frames)
                .stackLines(new ArrayList<>())
                .build();
        long now = System.currentTimeMillis();
        return FingerprintAggregator.AggregatedError.ofReplay("fp-335", e, 12, now - 3600_000, now, "生产");
    }

    private static CodeContext ctxWith(CodeContext.RequestContext rc) {
        return CodeContext.builder()
                .repoName("cloudonlineapi")
                .gitVersion("origin/master@97ad4b9")
                .lineVerified(true)
                .slices(new ArrayList<>())
                .stackFrames(new ArrayList<>())
                .tableMetas(new ArrayList<>())
                .requestContext(rc)
                .build();
    }

    private static CodeContext.RequestContext rc(String param, boolean truncated) {
        List<String> timeline = new ArrayList<>();
        timeline.add("15:53:00.740 RequestFilter.java:41 INFO [begin] 请求入站(入参见 requestParam 字段)");
        timeline.add("15:53:00.742 DoctorController.java:352 ERROR 病例详情pdf异常");
        return CodeContext.RequestContext.builder()
                .logId(LOG_ID)
                .requestMethod("GET")
                .requestUri("/doctor/printMedicalRecord")
                .requestParam(param)
                .timeline(timeline)
                .totalLines(truncated ? 40 : 2)
                .truncated(truncated)
                .elapsedMs(166)
                .build();
    }

    private String prompt(CodeContext ctx) {
        return prompts.buildUserPrompt(agg(), ctx, Optional.empty());
    }

    private String report(CodeContext ctx) {
        return reports.buildReport("AF-20261109-335", agg(), ctx, Optional.empty(), "");
    }

    // ---------- prompt 侧 ----------

    @Test
    void promptCarriesParamAndPointsAtRuleEight() {
        String p = prompt(ctxWith(rc(EMPTY_PARAM, false)));

        assertTrue(p.contains("## 同请求上下文"), "prompt 缺请求上下文块");
        assertTrue(p.contains("/doctor/printMedicalRecord"), "缺 requestUri");
        assertTrue(p.contains(EMPTY_PARAM), "缺实际入参原文——这是整块证据的核心");
        assertTrue(p.contains("system 第 8 条"), "未把该块与使用规则关联, 模型可能只看数据不看用法");
        assertTrue(p.contains("15:53:00.740"), "缺时间线");
    }

    /**
     * "没提取到"与"提取到空值"必须在文字上可区分。
     * 前者只是日志缺失, 后者({"orderId":[""]})恰恰是根因; 混为一谈会让模型
     * 把"未知"当成"空"或反过来, 两种误判方向都会导致修错层级。
     *
     * 注意断言必须写全句"该请求日志中未提取到": 本用例的 slices 为空,
     * prompt 里本来就会有一句既有的"(未提取到代码切片…)", 只断言"未提取到"
     * 两侧都会恒真——那是个会永远给绿灯的假测试。
     */
    @Test
    void promptDistinguishesMissingParamFromEmptyParam() {
        String empty = prompt(ctxWith(rc(EMPTY_PARAM, false)));
        assertTrue(empty.contains("- 实际入参: " + EMPTY_PARAM));
        assertFalse(empty.contains("该请求日志中未提取到"), "入参已提取到时不该声称未提取到");

        String missing = prompt(ctxWith(rc(null, false)));
        assertTrue(missing.contains("该请求日志中未提取到"), "param 为 null 时必须明说未提取到");
        assertTrue(missing.contains("不代表入参为空"), "必须阻止模型把\"未知\"读成\"空\"");
        assertFalse(missing.contains(EMPTY_PARAM), "param 为 null 时不得凭空造出一个空值入参");
    }

    @Test
    void promptDeclaresTruncationSoModelDoesNotOverInfer() {
        String p = prompt(ctxWith(rc(EMPTY_PARAM, true)));
        assertTrue(p.contains("节选"), "裁过时间线必须声明");
        assertTrue(p.contains("未列出的行不等于未执行"),
                "不写这句, 模型会把\"没看到某行\"当成\"某段代码没执行\"并据此下错误结论");
        assertTrue(p.contains("共 40 行"), "要给出总行数, 让人知道节选比例");
    }

    /** 回归防护: 没有请求上下文时 prompt 必须与接入前逐字一致(整块不出现, 不留空标题) */
    @Test
    void promptUnchangedWhenNoRequestContext() {
        String p = prompt(ctxWith(null));
        assertFalse(p.contains("同请求上下文"), "rc=null 时不该出现空块标题");
        assertFalse(p.contains("实际入参"));
        assertFalse(p.contains("执行时间线"));
        assertTrue(p.contains("## 业务堆栈帧"), "其余结构必须原样保留");
        assertTrue(p.contains("## 代码上下文"), "其余结构必须原样保留");
    }

    /** URI 缺失时要说清是 URI 没提取到, 不能渲染成 null 字串 */
    @Test
    void promptHandlesMissingUriWithoutLiteralNull() {
        CodeContext.RequestContext rc = CodeContext.RequestContext.builder()
                .logId(LOG_ID).requestMethod("GET").requestUri(null)
                .requestParam(EMPTY_PARAM).timeline(new ArrayList<>()).totalLines(1).build();
        String p = prompt(ctxWith(rc));
        assertTrue(p.contains("(未提取到 URI)"));
        assertFalse(p.contains("null"), "任何字段缺失都不得把 null 字串渲染给模型");
    }

    @Test
    void systemPromptTeachesEntryLayerFix() {
        String s = DiagnosisPromptBuilder.SYSTEM_PROMPT;
        assertTrue(s.contains("8. 请求上下文使用规范"), "system prompt 缺第 8 条");
        assertTrue(s.contains("入口未校验入参"), "未给出根因定性口径");
        assertTrue(s.contains("入口层"), "未指明修复该加在哪一层");
        assertTrue(s.contains("而不是在异常抛出的深处补判空"),
                "未点明错误做法——AF-20261109-335 的补丁正是修在深处");
        assertTrue(s.contains("本身就是事实"), "未强调空值入参是证据而非日志缺失");
    }

    // ---------- 报告侧 ----------

    @Test
    void reportCarriesRequestContextForHumanAudit() {
        String r = report(ctxWith(rc(EMPTY_PARAM, false)));

        assertTrue(r.contains("## 同请求上下文"), "报告缺该块, 人无法核对 LLM 依据的证据");
        assertTrue(r.contains(EMPTY_PARAM), "报告缺入参原文");
        assertTrue(r.contains(LOG_ID), "报告缺 logId, 人无法自己复查");
        assertTrue(r.contains("反查耗时 166ms"), "缺耗时, 无法评估这一步给链路加了多少延迟");
        // 该块必须在「代码上下文」之前: 叙事顺序是 出了什么错 -> 传了什么 -> 代码长什么样
        assertTrue(r.indexOf("同请求上下文") < r.indexOf("## 代码上下文"), "块顺序不对");
    }

    @Test
    void reportUnchangedWhenNoRequestContext() {
        String r = report(ctxWith(null));
        assertFalse(r.contains("同请求上下文"));
        assertTrue(r.contains("## 错误证据"), "其余结构必须原样保留");
        assertTrue(r.contains("## 代码上下文"));
    }
}
