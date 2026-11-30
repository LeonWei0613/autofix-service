package com.weizy.autofix.dingtalk;

import com.dingtalk.open.app.api.OpenDingTalkClient;
import com.dingtalk.open.app.api.OpenDingTalkStreamClientBuilder;
import com.dingtalk.open.app.api.callback.DingTalkStreamTopics;
import com.dingtalk.open.app.api.security.AuthClientCredential;
import com.dingtalk.open.app.stream.protocol.callback.CallbackResponsePayload;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.weizy.autofix.config.AutoFixProperties;
import com.weizy.autofix.dingtalk.ReplyIntentParser.Action;
import com.weizy.autofix.dingtalk.ReplyIntentParser.Intent;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 钉钉 Stream 入站通道: 官方 SDK 长连接收 @机器人 消息 → 意图解析 → 命令路由 → sessionWebhook 回复。
 * 参考 linglu-assistant DingTalkStreamChannel(已验证), 适配 autofix 的确定性命令模型。
 *
 * 与现有 webhook 出站的关系: Stream 是入站补充(收消息), webhook 出站(推卡片)保留不变。
 * 回复走 sessionWebhook(事件级临时回调, 无需 access_token, 有有效期)。
 */
@Slf4j
@Component
public class DingTalkStreamConsumer {

    private static final ObjectMapper OM = new ObjectMapper();
    private final AutoFixProperties props;
    private final ReplyCommandService commands;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    private final ExecutorService executor = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "autofix-dingtalk-msg");
        t.setDaemon(true);
        return t;
    });
    /** msgId 去重(最近 500 条): 防钉钉重推 */
    private final Set<String> seen = ConcurrentHashMap.newKeySet();
    private volatile OpenDingTalkClient streamClient;

    public DingTalkStreamConsumer(AutoFixProperties props, ReplyCommandService commands) {
        this.props = props;
        this.commands = commands;
    }

    @PostConstruct
    void start() {
        if (!props.getDingtalk().streamConfigured()) {
            log.info("[dingtalk-stream] 未配置/未启用, 入站通道不启动(不影响 webhook 出站)");
            return;
        }
        try {
            var dt = props.getDingtalk();
            streamClient = OpenDingTalkStreamClientBuilder.custom()
                    .credential(new AuthClientCredential(dt.getAppKey(), dt.getAppSecret()))
                    .registerCallbackListener(DingTalkStreamTopics.BOT_MESSAGE_TOPIC, this::onMessage)
                    .build();
            Thread t = new Thread(() -> {
                try {
                    streamClient.start();
                    log.info("[dingtalk-stream] SDK 已启动, 等待 @机器人 消息…");
                } catch (Exception e) {
                    log.error("[dingtalk-stream] SDK 启动失败: {}", e.getMessage(), e);
                }
            }, "dingtalk-stream");
            t.setDaemon(true);
            t.start();
        } catch (Exception e) {
            log.error("[dingtalk-stream] 客户端构建失败: {}", e.getMessage(), e);
        }
    }

    @PreDestroy
    void stop() {
        executor.shutdownNow();
        if (streamClient != null) {
            try { streamClient.stop(); } catch (Exception ignored) { }
        }
    }

    private CallbackResponsePayload onMessage(Object payload) {
        try {
            if (payload == null) return ok();
            JsonNode msg = OM.readTree(String.valueOf(payload));
            for (String key : java.util.List.of("data", "body")) {
                JsonNode inner = msg.path(key);
                if (inner.isObject() && !inner.isEmpty()) msg = inner;
            }
            String msgId = msg.path("msgId").asText("");
            String content = stripMention(msg.path("text").path("content").asText(""));
            String conversationId = msg.path("conversationId").asText("");
            String webhook = msg.path("sessionWebhook").asText("");

            // 去重
            if (!msgId.isBlank() && !seen.add(msgId)) {
                return ok();
            }
            if (seen.size() > 500) seen.clear();

            // 会话白名单
            String allowed = props.getDingtalk().getAllowedConversations();
            if (allowed != null && !allowed.isBlank() && !allowed.contains(conversationId)) {
                return ok();
            }
            if (content.isBlank() || webhook.isBlank()) return ok();

            log.info("[dingtalk-stream] 收到消息: conv={} content={}", conversationId,
                    content.length() > 80 ? content.substring(0, 80) + "…" : content);

            String text = content;
            String wh = webhook;
            executor.execute(() -> dispatch(text, wh));
        } catch (Exception e) {
            log.error("[dingtalk-stream] 解析失败: {}", e.getMessage(), e);
        }
        return ok();
    }

    private void dispatch(String text, String webhook) {
        try {
            Intent intent = ReplyIntentParser.parse(text);
            if (intent.action() == Action.DELIVER) {
                if (intent.afNo() == null) {
                    reply(webhook, "请带上工单号, 例: 直接修 AF-20261130-593");
                    return;
                }
                reply(webhook, "收到, 正在为 " + intent.afNo() + " 生成补丁并交付(分钟级, 完成后推送结果)…");
                String result = commands.executeDeliver(intent.afNo());
                reply(webhook, result);
            } else {
                String result = commands.execute(intent);
                reply(webhook, result);
            }
        } catch (Exception e) {
            log.error("[dingtalk-stream] 命令执行失败: {}", e.getMessage(), e);
            reply(webhook, "处理消息时出错: " + e.getMessage());
        }
    }

    /** 向 sessionWebhook 推送文本回复(无需 access_token) */
    private void reply(String sessionWebhook, String text) {
        try {
            if (text.length() > 1900) text = text.substring(0, 1900) + "\n…(已截断)";
            String body = OM.writeValueAsString(Map.of("msgtype", "text", "text", Map.of("content", text)));
            HttpRequest req = HttpRequest.newBuilder(URI.create(sessionWebhook))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body))
                    .timeout(Duration.ofSeconds(15))
                    .build();
            HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() != 200) {
                log.warn("[dingtalk-stream] 回复推送 HTTP {}", resp.statusCode());
            }
        } catch (Exception e) {
            log.warn("[dingtalk-stream] 回复推送失败: {}", e.getMessage());
        }
    }

    private String stripMention(String content) {
        if (content == null) return "";
        String s = content.replace("\u200B", "").trim();
        if (s.startsWith("@")) {
            int sp = s.indexOf(' ');
            if (sp > 0 && sp < 30) s = s.substring(sp + 1).trim();
        }
        return s;
    }

    private CallbackResponsePayload ok() {
        CallbackResponsePayload resp = new CallbackResponsePayload();
        resp.setResponse(Map.of("status", "SUCCESS", "message", "ok"));
        return resp;
    }
}