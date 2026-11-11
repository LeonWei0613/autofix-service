package com.weizy.autofix.card;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.weizy.autofix.config.AutoFixProperties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 钉钉群机器人推送(webhook + 加签)。
 * webhook/secret 均来自配置, 不落日志。
 */
@Slf4j
@Component
public class DingTalkCardSender {

    private final AutoFixProperties props;
    private final ObjectMapper mapper = new ObjectMapper();
    private volatile HttpClient http;

    public DingTalkCardSender(AutoFixProperties props) {
        this.props = props;
    }

    private HttpClient client() {
        if (http == null) {
            synchronized (this) {
                if (http == null) {
                    http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
                }
            }
        }
        return http;
    }

    public boolean send(String markdown) {
        return send(markdown, "AutoFix 诊断");
    }

    /**
     * @param title 钉钉通知栏/会话列表里显示的标题(**不是**正文里的一级标题)。
     *              为何要可传: 交付卡片如果沿用"AutoFix 诊断"这个标题, 群里看到的通知与
     *              点进去的内容就不一致, 人会按诊断卡片的心智模型处理它(看完就划走),
     *              而它实际是"有 MR 等你合"的待办。
     */
    public boolean send(String markdown, String title) {
        String webhook = props.getDingtalk().getWebhook();
        if (webhook == null || webhook.isBlank()) {
            log.warn("钉钉 webhook 未配置, 跳过推送(卡片仅落本地报告)");
            return false;
        }
        try {
            String url = signUrl(webhook, props.getDingtalk().getSecret());
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("msgtype", "markdown");
            body.put("markdown", Map.of("title", title, "text", markdown));

            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(Duration.ofSeconds(15))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body)))
                    .build();
            HttpResponse<String> resp = client().send(req, HttpResponse.BodyHandlers.ofString());
            boolean ok = resp.statusCode() == 200 && resp.body().contains("\"errcode\":0");
            if (!ok) {
                log.error("钉钉推送失败: HTTP {} body {}", resp.statusCode(), truncate(resp.body(), 200));
            } else {
                log.info("钉钉卡片推送成功");
            }
            return ok;
        } catch (Exception ex) {
            log.error("钉钉推送异常: {}", ex.getMessage());
            return false;
        }
    }

    /** 加签: timestamp+secret HmacSHA256 -> Base64 -> URLEncode */
    String signUrl(String webhook, String secret) throws Exception {
        if (secret == null || secret.isBlank()) {
            return webhook;
        }
        long ts = System.currentTimeMillis();
        String stringToSign = ts + "\n" + secret;
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        byte[] signData = mac.doFinal(stringToSign.getBytes(StandardCharsets.UTF_8));
        String sign = URLEncoder.encode(Base64.getEncoder().encodeToString(signData), StandardCharsets.UTF_8);
        String sep = webhook.contains("?") ? "&" : "?";
        return webhook + sep + "timestamp=" + ts + "&sign=" + sign;
    }

    private static String truncate(String s, int max) {
        return s == null ? "" : (s.length() <= max ? s : s.substring(0, max) + "...");
    }
}
