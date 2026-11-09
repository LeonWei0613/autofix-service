package com.weizy.autofix.llm;

import com.weizy.autofix.config.AutoFixProperties;
import com.weizy.autofix.context.CodeContext;
import com.weizy.autofix.patch.PatchGenerator;
import com.weizy.autofix.pipeline.GradingDecider;
import com.weizy.autofix.signal.ErrorEvent;
import com.weizy.autofix.signal.FingerprintAggregator;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 诊断 prompt 的 patch 契约 ↔ 补丁消费方(PatchGenerator/GradingDecider)的一致性。
 *
 * 干跑 6 天 3 次触发**全部 ABORTED**, 根因不是模型不会修, 而是 prompt 把 patch 定义成
 * "完整建议文本(代码片段/DDL)", 而消费方只认 unified diff——契约错配, 再好的诊断也出不了补丁。
 * 这里把契约两端钉在一起: prompt 教给模型的示例本身必须能过消费方的全部格式门禁,
 * 否则示例就是错的教材(模型照着写也照样被丢)。
 */
class DiagnosisPromptContractTest {

    private static final String EXAMPLE_PATH = "order-service/src/main/java/com/x/order/OrderServiceImpl.java";

    /**
     * prompt 第 7 条的格式示例: 按**整行**定位后连续取到空行为止, 再去掉排版缩进。
     * 不能用 substring(indexOf(...)): 那样首行从 '---' 处截断、丢了缩进,
     * dedent 算出的最小缩进就成了 0, 示例原样返回后过不了任何行首对齐的门禁。
     *
     * ⚠ 用空行做终止符意味着**示例里永远不能出现空行上下文**(diff 里空行写成一个空格)。
     * 两边夹击: 本方法会在空行处提前截断, 而 Java text block 又会把纯空格行的尾随空白吃掉
     * (除非用 \s 转义)。所以"空行也是上下文行"这条只在规则里说, 不往示例里摆。
     */
    private static String exampleDiff() {
        String[] lines = DiagnosisPromptBuilder.SYSTEM_PROMPT.split("\n", -1);
        int from = -1;
        for (int i = 0; i < lines.length; i++) {
            if (lines[i].stripLeading().equals("--- a/" + EXAMPLE_PATH)) {
                from = i;
                break;
            }
        }
        assertTrue(from > 0, "system prompt 里找不到 unified diff 格式示例");
        List<String> block = new ArrayList<>();
        for (int i = from; i < lines.length && !lines[i].isBlank(); i++) {
            block.add(lines[i]);
        }
        return dedent(String.join("\n", block) + "\n");
    }

    /** 去掉 prompt 排版缩进(取所有非空行的最小缩进), 还原出模型应当输出的原始 diff */
    private static String dedent(String block) {
        String[] lines = block.split("\n", -1);
        int min = Integer.MAX_VALUE;
        for (String l : lines) {
            if (l.isBlank()) {
                continue;
            }
            int i = 0;
            while (i < l.length() && l.charAt(i) == ' ') {
                i++;
            }
            min = Math.min(min, i);
        }
        if (min == Integer.MAX_VALUE || min == 0) {
            return block;
        }
        StringBuilder sb = new StringBuilder();
        for (String l : lines) {
            sb.append(l.length() >= min ? l.substring(min) : l).append('\n');
        }
        return sb.toString();
    }

    @Test
    void systemPromptDefinesPatchAsUnifiedDiff() {
        String p = DiagnosisPromptBuilder.SYSTEM_PROMPT;
        // 顶层 patch 的旧定义(散文/代码片段)必须已经消失, 否则模型仍按旧契约输出
        assertFalse(p.contains("完整建议文本(代码片段/DDL"),
                "顶层 patch 仍被定义成\"完整建议文本\", 与 PatchGenerator 的 diff 契约错配");
        assertTrue(p.contains("unified diff"), "system prompt 未声明 unified diff 契约");
        // 契约三要素 + 空字符串退路(宁缺毋滥: 没有把握就不出补丁, 不许散文占位)
        assertTrue(p.contains("--- a/<相对路径>"), "缺文件头格式说明");
        assertTrue(p.contains("+++ b/<相对路径>"), "缺文件头格式说明");
        assertTrue(p.contains("@@ -<原文件起始行>,<原块行数> +<新文件起始行>,<新块行数> @@"), "缺 hunk 头格式说明");
        assertTrue(p.contains("空字符串"), "未给出\"没把握就留空\"的退路, 模型会硬凑散文");
        // suggestions[].patch 只渲染给人看, 必须与顶层 patch 区分开, 否则 SQL 建议也被迫写成 diff
        assertTrue(p.contains("给人看的自由文本"), "未区分 suggestions[].patch(展示用) 与顶层 patch(机器消费)");
    }

    /**
     * 2026-11-06 三类 ABORTED 的 prompt 侧成因。
     *
     * 一是路径: 规则 7 要求"用切片标题里给出的仓库内相对路径", 但格式示例给的是**不带
     * 模块前缀**的单模块形状——示例与规则冲突时模型跟示例走, 于是丢了 chat-service/ 这一段
     * (git apply 报 does not exist)。二是缩进: 上下文行少写 1 个空格就足以让整条补丁被拒。
     * 三是块尾: 见 taughtExampleEndsWithTrailingContextAsTheRuleRequires。
     * 三处的共同根因都是**示例与规则不一致**, 所以修的时候两边要一起钉。
     */
    @Test
    void systemPromptTeachesModulePrefixAndExactIndentation() {
        String p = DiagnosisPromptBuilder.SYSTEM_PROMPT;
        assertTrue(p.contains("逐字照抄"), "路径规则未要求逐字照抄, 模型会自行增删路径段");
        assertTrue(p.contains("不得删掉任何一段"), "未禁止删路径段, 多模块仓库会丢模块目录前缀");
        assertTrue(p.contains("模块目录前缀"), "未点明多模块仓库的路径形状");
        // 示例本身必须是多模块形状: 示例是模型最直接模仿的对象, 与规则冲突时模型跟示例走
        assertTrue(p.contains("--- a/order-service/src/main/java/"), "格式示例仍是不带模块前缀的形状");
        assertTrue(p.contains("单模块仓库的切片"), "未说明单模块仓库没这一段, 模型会给 cloud 系硬补前缀");
        assertTrue(p.contains("少一个空格"), "未强调缩进空格数必须完全一致(AF-425 的实际失败原因)");
    }

    @Test
    void taughtExamplePassesEveryConsumerFormatGate() {
        String diff = exampleDiff();
        // ①②③ 与 PatchGenerator.generate 的前三道门禁逐一对齐(第四道 git apply --check 需真实仓库, 不在此测)
        assertTrue(PatchGenerator.looksLikeDiff(diff), "示例过不了 looksLikeDiff——教的就是错的格式");
        assertEquals(List.of(EXAMPLE_PATH), PatchGenerator.parseFiles(diff),
                "示例解析不出唯一目标文件(缺 +++ b/ 行)");
        assertEquals(5, PatchGenerator.countPlusLines(diff), "示例 + 行统计与预期不符");
        // 示例本身不得踩安全红线: 否则模型照示例写出的补丁永远进不了流程
        GradingDecider.Grade grade = new GradingDecider(new AutoFixProperties()).decide(diff, Optional.empty());
        assertFalse(grade.redline(), "示例路径命中红线(" + grade.reasons() + "), 换个中性示例");
    }

    @Test
    void taughtExampleHunkCountsAreSelfConsistent() {
        // @@ 里的两个行数必须与块内实际行数相符: 示例算错, 模型就会跟着算错, git apply 直接报错
        String[] lines = exampleDiff().split("\n", -1);
        String hunkHeader = null;
        int context = 0;
        int minus = 0;
        int plus = 0;
        for (String l : lines) {
            if (l.startsWith("@@")) {
                hunkHeader = l;
            } else if (hunkHeader != null && l.startsWith(" ")) {
                context++;
            } else if (hunkHeader != null && l.startsWith("-")) {
                minus++;
            } else if (hunkHeader != null && l.startsWith("+")) {
                plus++;
            }
        }
        assertNotNull(hunkHeader, "示例缺 @@ hunk 头");
        assertEquals("@@ -40,8 +40,11 @@", hunkHeader.strip(), "示例 hunk 头与预期不符");
        assertEquals(8, context + minus, "原块行数 != 上下文行数 + '-' 行数");
        assertEquals(11, context + plus, "新块行数 != 上下文行数 + '+' 行数");
    }

    /**
     * 2026-11-06 AF-20261106-425 第 6 次回放的死因: 前四类结构缺陷(模块前缀/缩进/块尾上下文/
     * hunk 计数)已全部消失, 但 LLM 把上下文里的一个**空行**跳过了(真实文件第 47 行是空行,
     * 补丁的上下文从第 46 行直接接到第 48 行), 于是 git 报 patch does not apply :40。
     *
     * 实测定性: 把那一个空行补回去(并同步把 hunk 头的 8/13 改成 9/14)后, **严格模式 exit=0
     * 直接通过**, 不需要 --ignore-whitespace / --recount / --unidiff-zero 中任何一个。
     * 所以这一档不是 git 太严, 是补丁抄漏了行——修 prompt 而不是继续放宽 apply 门禁。
     */
    @Test
    void systemPromptTeachesBlankContextLinesMustBeKept() {
        String p = DiagnosisPromptBuilder.SYSTEM_PROMPT;
        assertTrue(p.contains("空行也是上下文行"),
                "未说明空行也得抄, 模型会把切片里的空行当作排版噪声跳过");
        assertTrue(p.contains("行首一个空格, 后面什么都不写"),
                "未给出空行在 diff 里的具体写法, 模型会输出 0 字符的空行");
    }

    /**
     * 2026-11-06 AF-20261106-425 第 5 次回放的真凶: 两个 hunk **都以 '+' 行结尾**, 块尾没有上下文行。
     *
     * git apply 严格模式对"块尾零上下文且改动不在文件末尾"的 hunk 一律拒绝(实测: lead=1 trail=0
     * -> exit=1 patch does not apply; 同一 hunk 补上尾随上下文 -> 严格模式 exit=0)。
     *
     * 规则 7 早就写了"改动点上下各留 3 行", 但**示例只给了 1 行**——示例与规则冲突时模型跟示例走
     * (与"模块前缀"那一档同一个病), 于是 AF-425 两个 hunk 的前置上下文都恰好是 1 行。
     * 所以这里同时钉住两件事: 规则得写硬, 示例得自己遵守。
     */
    @Test
    void taughtExampleEndsWithTrailingContextAsTheRuleRequires() {
        String p = DiagnosisPromptBuilder.SYSTEM_PROMPT;
        assertTrue(p.contains("块的最后一行必须是上下文行"),
                "未把'块尾必须是上下文行'写成硬规则, 模型会拿 '+' 行收尾");
        assertTrue(p.contains("文件末尾"), "未说明唯一例外(改动落在文件末尾), 模型会以为总得硬凑上下文");

        List<String> body = new ArrayList<>();
        boolean inHunk = false;
        for (String l : exampleDiff().split("\n", -1)) {
            if (l.startsWith("@@")) {
                inHunk = true;
            } else if (inHunk && !l.isBlank()) {
                body.add(l);
            }
        }
        assertFalse(body.isEmpty(), "示例缺 hunk 体");
        assertTrue(body.get(body.size() - 1).startsWith(" "),
                "示例以 '+'/'-' 行收尾——教的正是要避免的形状: " + body.get(body.size() - 1));

        int lead = 0;
        for (String l : body) {
            if (!l.startsWith(" ")) {
                break;
            }
            lead++;
        }
        int trail = 0;
        for (int i = body.size() - 1; i >= 0; i--) {
            if (!body.get(i).startsWith(" ")) {
                break;
            }
            trail++;
        }
        // 规则说"上下各留 3 行", 示例就得是 3/3: 示例比规则少, 模型就照示例少写(AF-425 实测 lead=1)
        assertEquals(3, lead, "示例前置上下文不是 3 行, 与规则'上下各留 3 行'冲突");
        assertEquals(3, trail, "示例尾随上下文不是 3 行, 与规则'上下各留 3 行'冲突");
    }

    @Test
    void parsesDiffWithEscapedNewlines() throws Exception {
        LlmDiagnosis d = client().parseJson("""
                {"root_cause":"SQL 拼接尾逗号","confidence":"high","summary":"x",
                 "patch":"--- a/Foo.java\\n+++ b/Foo.java\\n@@ -1 +1 @@\\n-a\\n+b\\n"}""");
        assertNotNull(d);
        assertTrue(d.valid());
        assertTrue(PatchGenerator.looksLikeDiff(d.getPatch()), "转义换行的 diff 未被还原成多行文本");
        assertEquals(List.of("Foo.java"), PatchGenerator.parseFiles(d.getPatch()));
    }

    /**
     * patch 是多行 diff 后, 模型把真实换行直接写进 JSON 字符串是高发失误。
     * Jackson 默认严格模式会整条解析失败 -> 诊断降级为空, 连根因分析都丢了(比 ABORTED 更糟),
     * 所以解析器放开了"未转义控制字符"这一项。
     */
    @Test
    void parsesDiffWithLiteralNewlinesInsideJsonString() throws Exception {
        // 用 text block 表达"JSON 字符串内含未转义控制字符": text block 的行分隔符
        // 本身就是那个未转义的真实换行, 不需要写任何转义序列
        String raw = """
                {"root_cause":"空指针","confidence":"high","summary":"x",
                "patch":"--- a/Foo.java
                +++ b/Foo.java
                @@ -1 +1 @@
                -a
                +b
                "}""";
        LlmDiagnosis d = client().parseJson(raw);
        assertNotNull(d, "字符串内真实换行导致整条诊断解析失败");
        assertTrue(d.valid());
        assertTrue(PatchGenerator.looksLikeDiff(d.getPatch()));
        assertEquals("--- a/Foo.java\n+++ b/Foo.java\n@@ -1 +1 @@\n-a\n+b\n", d.getPatch());
    }

    /** 生产实况: patch 填自然语言 -> 消费方判 ABORTED。契约改完后这仍是唯一的合法拦截行为 */
    @Test
    void prosePatchIsRejectedNotRepaired() throws Exception {
        LlmDiagnosis d = client().parseJson("""
                {"root_cause":"UPDATE 语句 set 子句尾逗号导致 Druid 解析失败","confidence":"high","summary":"x",
                 "patch":"修改 batchUpdate 的 SQL 模板: 移除 set 子句最后一个赋值项后的多余逗号"}""");
        assertNotNull(d);
        assertTrue(d.patchReady(), "high 置信度应具备补丁资格(资格判定与格式无关)");
        assertFalse(PatchGenerator.looksLikeDiff(d.getPatch()), "散文不该被误判成 diff");
        assertEquals(List.of(), PatchGenerator.parseFiles(d.getPatch()));
    }

    @Test
    void emptyPatchIsValidDiagnosisWithoutPatch() throws Exception {
        LlmDiagnosis d = client().parseJson("""
                {"root_cause":"需人工评估的 DDL 变更","confidence":"high","summary":"x","patch":""}""");
        assertNotNull(d);
        assertTrue(d.valid(), "空 patch 是合法的\"只出诊断\"形态, 不该被判无效");
        assertEquals("", d.getPatch());
    }

    /**
     * 第 7 条要求模型用"切片标题里的仓库内相对路径"和"从第 N 行起"推 @@ 行号——
     * 这两个事实必须真的出现在 user prompt 里, 否则契约在物理上无法满足。
     */
    @Test
    void userPromptCarriesPathAndStartLineNeededByDiffContract() {
        CodeContext ctx = CodeContext.builder()
                .repoName("cloudreportapi")
                .gitVersion("origin/master@0e562dbe")
                .lineVerified(true)
                .slices(List.of(CodeContext.CodeSlice.builder()
                        .className("CashierPerformanceProcessServiceImpl")
                        .file(EXAMPLE_PATH)
                        .methodName("batchUpdate")
                        .startLine(40)
                        .code("    public void batchUpdate() {\n        mapper.update();\n    }\n")
                        .lineMatched(true)
                        .build()))
                .build();
        String prompt = new DiagnosisPromptBuilder().buildUserPrompt(agg(), ctx, Optional.empty());
        assertTrue(prompt.contains(EXAMPLE_PATH), "user prompt 未给出仓库内相对路径, 模型无从写 +++ b/ 行");
        assertTrue(prompt.contains("从第 40 行起"), "user prompt 未给出切片起始行, 模型无从推 @@ 行号");
        assertTrue(prompt.contains("mapper.update();"), "切片正文缺失, 上下文行无法逐字复制");
    }

    private static LlmClient client() {
        // ReviewPromptBuilder 需注入 AutoFixProperties(diff 字符预算来自 patch.review-diff-chars)
        return new LlmClient(new AutoFixProperties(), new DiagnosisPromptBuilder(),
                new ReviewPromptBuilder(new AutoFixProperties()));
    }

    private static FingerprintAggregator.AggregatedError agg() {
        List<String> frames = new ArrayList<>();
        frames.add("com.x.CashierPerformanceProcessServiceImpl.batchUpdate(CashierPerformanceProcessServiceImpl.java:41)");
        // ErrorEvent 只有 @Builder 构造路径(无无参构造器); 集合字段必须显式给,
        // @Builder 会忽略字段初始化表达式, 漏 set 得到 null 会让 callChain() NPE
        ErrorEvent e = ErrorEvent.builder()
                .logstore("cloudreportapi")
                .exceptionType("java.sql.SQLException")
                .exceptionMsg("sql injection violation")
                .file("CashierPerformanceProcessServiceImpl.java")
                .line(41)
                .businessFrames(frames)
                .stackLines(new ArrayList<>())
                .build();
        long now = System.currentTimeMillis();
        return FingerprintAggregator.AggregatedError.ofReplay("fp-1", e, 7, now - 3600_000, now, "预发");
    }
}
