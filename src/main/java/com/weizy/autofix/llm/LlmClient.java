package com.weizy.autofix.llm;

import com.fasterxml.jackson.core.json.JsonReadFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.weizy.autofix.config.AutoFixProperties;
import com.weizy.autofix.context.CodeContext;
import com.weizy.autofix.ledger.Pattern;
import com.weizy.autofix.patch.WorktreeContext;
import com.weizy.autofix.signal.FingerprintAggregator;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Optional;

/**
 * LLM 诊断客户端: OpenAI 兼容协议(当前指向百炼兼容模式; 切公司资源仅改 base-url/key 配置)。
 * 输出仅为建议文本, 不产生任何落盘动作。
 *
 * 全部对外方法最终都收敛到 {@link #chat(LlmStage, String, String)} 一个出口, token 计量
 * 因此只需在这一处埋点即可覆盖诊断/审查/修订/自检四条路径, 不存在漏埋的调用点。
 * 计量分两层: 本类打调用级明细, {@link TokenMeter} 按任务(一条工单)累计——任务边界由
 * AutoFixPipeline.runOnce 与 PatchReplayService.replay 负责开启与结算。
 */
@Slf4j
@Component
public class LlmClient {

    private final AutoFixProperties props;
    private final DiagnosisPromptBuilder promptBuilder;
    private final ReviewPromptBuilder reviewPromptBuilder;
    /**
     * 诊断/审查 JSON 解析器: 只放开"字符串内未转义控制字符"这一项严格性。
     * 顶层 patch 是 unified diff(system 第 7 条契约), 模型越是老实按多行 diff 输出,
     * 越容易把真实换行直接写进 JSON 字符串——Jackson 默认严格模式下这会整条解析失败,
     * 诊断降级为空(比 ABORTED 更糟: 连根因分析都丢了)。这里不做任何猜测式修补,
     * 字段语义与校验一律不变。
     */
    private final ObjectMapper mapper = JsonMapper.builder()
            .enable(JsonReadFeature.ALLOW_UNESCAPED_CONTROL_CHARS)
            .build();
    private volatile HttpClient http;

    public LlmClient(AutoFixProperties props, DiagnosisPromptBuilder promptBuilder,
                     ReviewPromptBuilder reviewPromptBuilder) {
        this.props = props;
        this.promptBuilder = promptBuilder;
        this.reviewPromptBuilder = reviewPromptBuilder;
    }

    private HttpClient client() {
        if (http == null) {
            synchronized (this) {
                if (http == null) {
                    http = HttpClient.newBuilder()
                            .connectTimeout(Duration.ofSeconds(15))
                            .build();
                }
            }
        }
        return http;
    }

    /**
     * 诊断一个聚合错误; 网络/解析失败返回 empty(pipeline 降级为纯证据卡)。
     *
     * buildUserPrompt 故意放在 try 之外: 它抛异常属于程序错误(如上下文字段为 null),
     * 不能让这类 bug 被当成"LLM 不可用"吞掉, 否则会推出一张看似正常、
     * 实则缺了诊断的卡片。异常逃到 pipeline 会被计入 failed 并出现在 /run/now 的 failedItems 里。
     *
     * @param pattern 模式库命中结果(可空); 命中时历史结论注入 prompt 供 LLM 验证
     */
    public Optional<LlmDiagnosis> diagnose(FingerprintAggregator.AggregatedError agg, CodeContext ctx,
                                           Optional<Pattern> pattern) {
        String key = props.getLlm().getApiKey();
        if (key == null || key.isBlank()) {
            log.warn("LLM key 未配置, 跳过诊断");
            return Optional.empty();
        }
        String userPrompt = promptBuilder.buildUserPrompt(agg, ctx, pattern);
        try {
            String content = chat(LlmStage.DIAGNOSE, userPrompt);
            LlmDiagnosis d = parseJson(content);
            if (d == null || !d.valid()) {
                log.warn("LLM 输出无法解析为有效诊断: {}", SlsErrorPullerLite.truncate(content, 200));
                return Optional.empty();
            }
            return Optional.of(d);
        } catch (Exception ex) {
            // 带栈: 只记 getMessage() 时 JSON 解析/超时类错误看不出是哪一步挂的
            log.error("LLM 调用失败: {}", ex.getMessage(), ex);
            return Optional.empty();
        }
    }

    /** 链路自检: 极短 prompt 验证 endpoint/key/model 三项配置可用 */
    public Optional<String> ping() {
        try {
            return Optional.of(chat(LlmStage.PING, "请只回复一个JSON对象: {\"ok\":true}"));
        } catch (Exception ex) {
            log.error("LLM 连通性测试失败: {}", ex.getMessage());
            return Optional.empty();
        }
    }

    /**
     * V2.2 补丁自审(DiffChecklistGate 消费): 四要素对照裁定。
     * 网络/解析失败返回 empty, gate 按"无法判定"降级——不把基础设施故障当成补丁问题。
     */
    public Optional<LlmReview> reviewPatch(WorktreeContext ctx) {
        String key = props.getLlm().getApiKey();
        if (key == null || key.isBlank()) {
            return Optional.empty();
        }
        try {
            String content = chat(LlmStage.REVIEW, ReviewPromptBuilder.REVIEW_SYSTEM_PROMPT,
                    reviewPromptBuilder.buildChecklistPrompt(ctx));
            return parseReview(content);
        } catch (Exception ex) {
            log.error("补丁自审 LLM 调用失败: {}", ex.getMessage());
            return Optional.empty();
        }
    }

    /**
     * V2.2 补丁修订(ReviewPipeline 修订轮消费): 输出修订后的完整 diff 文本;
     * LLM 明确放弃(revised:false)或调用失败返回 empty——调用方终止修订, 不硬凑。
     */
    public Optional<String> revisePatch(WorktreeContext ctx, java.util.List<String> findings) {
        String key = props.getLlm().getApiKey();
        if (key == null || key.isBlank()) {
            return Optional.empty();
        }
        try {
            String content = chat(LlmStage.REVISE, ReviewPromptBuilder.REVIEW_SYSTEM_PROMPT,
                    reviewPromptBuilder.buildRevisePrompt(ctx, findings));
            String s = content.trim();
            // LLM 放弃修订: 返回 {"revised": false, ...}
            if (s.startsWith("{") && s.contains("\"revised\"")) {
                JsonNode node = mapper.readTree(s.substring(s.indexOf('{'), s.lastIndexOf('}') + 1));
                if (!node.path("revised").asBoolean(true)) {
                    log.info("LLM 放弃修订: {}", node.path("reason").asText("(未说明)"));
                    return Optional.empty();
                }
                return Optional.empty();
            }
            return Optional.of(s);
        } catch (Exception ex) {
            log.error("补丁修订 LLM 调用失败: {}", ex.getMessage());
            return Optional.empty();
        }
    }

    /**
     * 补丁格式修复(PatchFormatFixer 消费): 只修 unified diff 的**结构**, 不改修复语义。
     *
     * 与 revisePatch 的区别很关键: revisePatch 是"审查发现内容有问题, 让模型改内容",
     * 那里模型有动机为了过 gate 而弱化修复(即"硬凑"); 本方法的输入是一个
     * **内容可能完全正确、只是格式坏了**的补丁(git 报 corrupt patch), 任务是机械的
     * 格式订正(补行首标记/空行补空格/修正 @@ 行数), 不涉及内容取舍。
     *
     * LLM 明确放弃(fixed:false)或调用失败返回 empty —— 调用方按原样 ABORTED, 不硬凑。
     */
    public Optional<String> fixPatchFormat(String patch, String gitError) {
        String key = props.getLlm().getApiKey();
        if (key == null || key.isBlank()) {
            return Optional.empty();
        }
        if (patch == null || patch.isBlank()) {
            return Optional.empty();
        }
        try {
            String content = chat(LlmStage.FORMAT_FIX, ReviewPromptBuilder.FORMAT_FIX_SYSTEM_PROMPT,
                    reviewPromptBuilder.buildFormatFixPrompt(patch, gitError));
            String s = content.trim();
            // LLM 放弃修复: 返回 {"fixed": false, "reason": ...}
            if (s.startsWith("{") && s.contains("\"fixed\"")) {
                JsonNode node = mapper.readTree(s.substring(s.indexOf('{'), s.lastIndexOf('}') + 1));
                log.info("LLM 放弃格式修复: {}", node.path("reason").asText("(未说明)"));
                return Optional.empty();
            }
            return Optional.of(s);
        } catch (Exception ex) {
            log.error("补丁格式修复 LLM 调用失败: {}", ex.getMessage());
            return Optional.empty();
        }
    }

    private Optional<LlmReview> parseReview(String content) throws Exception {
        String s = content.trim();
        int l = s.indexOf('{');
        int r = s.lastIndexOf('}');
        if (l < 0 || r <= l) {
            return Optional.empty();
        }
        LlmReview review = mapper.readValue(s.substring(l, r + 1), LlmReview.class);
        return review.valid() ? Optional.of(review) : Optional.empty();
    }

    String chat(LlmStage stage, String userPrompt) throws Exception {
        return chat(stage, DiagnosisPromptBuilder.SYSTEM_PROMPT, userPrompt);
    }

    /** V2.2: 审查/修订阶段用独立 system 人设(裁定者而非诊断者) */
    String chat(LlmStage stage, String systemPrompt, String userPrompt) throws Exception {
        String url = props.getLlm().getBaseUrl().replaceAll("/+$", "") + "/chat/completions";
        String body = mapper.writeValueAsString(new java.util.LinkedHashMap<>() {{
            put("model", props.getLlm().getModel());
            put("temperature", 0.2);
            put("messages", java.util.List.of(
                    java.util.Map.of("role", "system", "content", systemPrompt),
                    java.util.Map.of("role", "user", "content", userPrompt)));
        }});

        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofSeconds(props.getLlm().getTimeoutSeconds()))
                .header("Authorization", "Bearer " + key())
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();

        long t0 = System.currentTimeMillis();
        HttpResponse<String> resp = client().send(req, HttpResponse.BodyHandlers.ofString());
        long elapsedMs = System.currentTimeMillis() - t0;
        if (resp.statusCode() / 100 != 2) {
            throw new IllegalStateException("LLM HTTP " + resp.statusCode() + ": " + SlsErrorPullerLite.truncate(resp.body(), 300));
        }
        JsonNode root = mapper.readTree(resp.body());
        // token 计量放在 content 校验**之前**: "无 content"的异常响应(如被安全策略拦截、
        // 模型只回了空串)同样已经吃掉了整个 prompt 的输入 token, 先记账再抛异常才不漏这笔钱
        TokenUsage usage = TokenUsage.from(root);
        logUsage(stage, usage, elapsedMs);
        TokenMeter.record(stage, usage, elapsedMs);

        JsonNode content = root.path("choices").path(0).path("message").path("content");
        if (content.isMissingNode() || content.asText().isBlank()) {
            throw new IllegalStateException("LLM 返回无 content");
        }
        return content.asText();
    }

    /**
     * 调用级明细。usage 缺失走 WARN 而不是静默记 0: 静默 0 会让计量退化成"日志一切正常
     * 但数字全是假的", 而这种退化要等到拿它做成本决策时才会被发现。
     */
    private void logUsage(LlmStage stage, TokenUsage usage, long elapsedMs) {
        if (!usage.present()) {
            log.warn("LLM 调用[{}] 响应无 usage 字段, 本次 token 无法计量(model={} 耗时 {}ms);"
                            + " 持续出现说明 endpoint 非 OpenAI 兼容或网关裁剪了该字段",
                    stage.label(), props.getLlm().getModel(), elapsedMs);
            return;
        }
        log.info("LLM 调用[{}] model={} 输入 {} tokens · 输出 {} tokens · 合计 {} tokens · 耗时 {}ms",
                stage.label(), props.getLlm().getModel(),
                usage.promptTokens(), usage.completionTokens(), usage.totalTokens(), elapsedMs);
    }

    /** 剥围栏/前后噪声, 提取第一个 { 到最后一个 } */
    LlmDiagnosis parseJson(String content) throws Exception {
        String s = content.trim();
        int l = s.indexOf('{');
        int r = s.lastIndexOf('}');
        if (l < 0 || r <= l) {
            return null;
        }
        String json = s.substring(l, r + 1);
        return mapper.readValue(json, LlmDiagnosis.class);
    }

    /** key 不落日志 */
    private String key() {
        return props.getLlm().getApiKey();
    }

    /** 内部小工具(避免循环依赖) */
    static class SlsErrorPullerLite {
        static String truncate(String s, int max) {
            return s == null ? "" : (s.length() <= max ? s : s.substring(0, max) + "...");
        }
    }
}
