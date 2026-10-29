package com.weizy.autofix.llm;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.weizy.autofix.config.AutoFixProperties;
import com.weizy.autofix.context.CodeContext;
import com.weizy.autofix.ledger.Pattern;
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
 */
@Slf4j
@Component
public class LlmClient {

    private final AutoFixProperties props;
    private final DiagnosisPromptBuilder promptBuilder;
    private final ObjectMapper mapper = new ObjectMapper();
    private volatile HttpClient http;

    public LlmClient(AutoFixProperties props, DiagnosisPromptBuilder promptBuilder) {
        this.props = props;
        this.promptBuilder = promptBuilder;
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
            String content = chat(userPrompt);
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
            return Optional.of(chat("请只回复一个JSON对象: {\"ok\":true}"));
        } catch (Exception ex) {
            log.error("LLM 连通性测试失败: {}", ex.getMessage());
            return Optional.empty();
        }
    }

    String chat(String userPrompt) throws Exception {
        String url = props.getLlm().getBaseUrl().replaceAll("/+$", "") + "/chat/completions";
        String body = mapper.writeValueAsString(new java.util.LinkedHashMap<>() {{
            put("model", props.getLlm().getModel());
            put("temperature", 0.2);
            put("messages", java.util.List.of(
                    java.util.Map.of("role", "system", "content", DiagnosisPromptBuilder.SYSTEM_PROMPT),
                    java.util.Map.of("role", "user", "content", userPrompt)));
        }});

        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofSeconds(props.getLlm().getTimeoutSeconds()))
                .header("Authorization", "Bearer " + key())
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();

        HttpResponse<String> resp = client().send(req, HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() / 100 != 2) {
            throw new IllegalStateException("LLM HTTP " + resp.statusCode() + ": " + SlsErrorPullerLite.truncate(resp.body(), 300));
        }
        JsonNode root = mapper.readTree(resp.body());
        JsonNode content = root.path("choices").path(0).path("message").path("content");
        if (content.isMissingNode() || content.asText().isBlank()) {
            throw new IllegalStateException("LLM 返回无 content");
        }
        return content.asText();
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
