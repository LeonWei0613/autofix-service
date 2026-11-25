package com.weizy.autofix.pipeline;

import com.weizy.autofix.card.DingTalkCardSender;
import com.weizy.autofix.config.AutoFixProperties;
import com.weizy.autofix.llm.LlmClient;
import com.weizy.autofix.signal.SlsErrorPuller;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 本地调试接口: /health 状态检查, /run/now 手动触发一轮(不用等定时),
 * /run/now?dryRun=true 试跑(不推钉钉/不写台账/不动游标)。
 */
@RestController
@RequestMapping
@RequiredArgsConstructor
public class TriggerController {

    private final AutoFixPipeline pipeline;
    private final AutoFixProperties props;
    private final DingTalkCardSender cardSender;
    private final LlmClient llmClient;
    private final SlsErrorPuller puller;

    /** SLS 链路自检: 同窗口(最近8h)多 query 变体命中对比, 定位拉取问题 */
    @PostMapping("/test/sls")
    public Map<String, Object> testSls() {
        long to = System.currentTimeMillis() / 1000;
        return puller.probeQueries(to - 8 * 3600, to);
    }

    /** LLM 链路自检: 验证 token plan 网关 endpoint/key/model, 不依赖 SLS */
    @PostMapping("/test/llm")
    public Map<String, Object> testLlm() {
        java.util.Optional<String> r = llmClient.ping();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("llmOk", r.isPresent());
        m.put("model", props.getLlm().getModel());
        m.put("reply", r.map(s -> s.length() > 200 ? s.substring(0, 200) : s).orElse(""));
        return m;
    }

    /** 钉钉链路自检: 用已配置的 webhook+加签发一条测试卡片, 不依赖 SLS/LLM */
    @PostMapping("/test/card")
    public Map<String, Object> testCard() {
        String demo = "### AutoFix 链路自检\n\n**时间**: "
                + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"))
                + "\n\n看到这条消息说明 webhook 与加签配置正确。\n\n等 SLS AK 与 LLM key 填入后, 调 POST /run/now 触发全链路。";
        boolean ok = cardSender.send(demo);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("sent", ok);
        m.put("dingtalkConfigured", !props.getDingtalk().getWebhook().isBlank());
        return m;
    }

    @GetMapping("/health")
    public Map<String, Object> health() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("service", "autofix-service");
        m.put("ready", props.ready());
        // slsConfigured 原先只查 AK ID 不查 secret: secret 空着它也报 true,
        // 2026-11-16 实际误导过一次(新 ID 已填、secret 未填, 拉取报 Empty key 而 health 全绿)。
        // 故改成"真能用"的语义(ID 与 secret 都非空), 并逐项暴露以便定位缺哪一项;
        // ready() 是完整判据但不说缺哪项, 两者互补。
        m.put("slsConfigured", !props.getSls().getAccessKeyId().isBlank()
                && !props.getSls().getAccessKeySecret().isBlank());
        m.put("slsSecretConfigured", !props.getSls().getAccessKeySecret().isBlank());
        m.put("llmConfigured", !props.getLlm().getApiKey().isBlank());
        m.put("dingtalkConfigured", !props.getDingtalk().getWebhook().isBlank());
        m.put("logstores", props.getSls().getLogstores());
        m.put("repoMapped", props.getRepos().keySet());
        m.put("ipFilter", props.getEnv().getIpFilters());
        return m;
    }

    /**
     * 触发一轮全链路。
     * dryRun=true 为试跑: 用回看窗口重拉、绕过降噪去重、不推钉钉、不写台账,
     * 报告落 reports/dryrun/ 并在响应里回显路径。改完代码用它验证, 不会吵群。
     */
    @PostMapping("/run/now")
    public Map<String, Object> runNow(@RequestParam(name = "dryRun", defaultValue = "false") boolean dryRun) {
        return pipeline.runOnce(dryRun);
    }
}
