package com.weizy.autofix.pipeline;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.weizy.autofix.card.CardBuilder;
import com.weizy.autofix.card.DingTalkCardSender;
import com.weizy.autofix.config.AutoFixProperties;
import com.weizy.autofix.context.CodeContext;
import com.weizy.autofix.context.CodeContextProvider;
import com.weizy.autofix.ledger.FixRecordStore;
import com.weizy.autofix.llm.LlmClient;
import com.weizy.autofix.llm.LlmDiagnosis;
import com.weizy.autofix.report.ReportWriter;
import com.weizy.autofix.signal.ErrorEvent;
import com.weizy.autofix.signal.FingerprintAggregator;
import com.weizy.autofix.signal.SlsErrorPuller;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 主流水线: 拉取 -> 指纹聚合 -> 降噪去重 -> 代码上下文 -> LLM 诊断 -> 卡片推送 -> 报告/台账。
 * 全部处理成功后才推进游标; 单条失败不影响其他条目。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class AutoFixPipeline {

    private final AutoFixProperties props;
    private final SlsErrorPuller puller;
    private final FingerprintAggregator aggregator;
    private final CodeContextProvider contextProvider;
    private final LlmClient llmClient;
    private final CardBuilder cardBuilder;
    private final DingTalkCardSender cardSender;
    private final ReportWriter reportWriter;
    private final FixRecordStore ledger;

    private final ObjectMapper mapper = new ObjectMapper();
    private final java.util.concurrent.atomic.AtomicBoolean running = new java.util.concurrent.atomic.AtomicBoolean(false);

    @PostConstruct
    public void init() {
        ledger.init();
    }

    @Scheduled(fixedDelayString = "${autofix.schedule.fixed-delay-ms:1800000}", initialDelayString = "15000")
    public void scheduledRun() {
        runOnce();
    }

    /** 执行一轮; 返回结果摘要(供 /run/now 展示) */
    public Map<String, Object> runOnce() {
        Map<String, Object> summary = new HashMap<>();
        if (!running.compareAndSet(false, true)) {
            summary.put("status", "BUSY");
            return summary;
        }
        long to = System.currentTimeMillis() / 1000;
        long from = loadCursor(props.getSls().getLookbackMinutes() * 60L, to);
        try {
            List<ErrorEvent> events = puller.pull(from, to);
            List<FingerprintAggregator.AggregatedError> aggs = aggregator.aggregate(events);
            int pushed = 0;
            int deduped = 0;
            int failed = 0;
            for (FingerprintAggregator.AggregatedError agg : aggs) {
                try {
                    Outcome o = processOne(agg);
                    if (o == Outcome.PUSHED) {
                        pushed++;
                    } else if (o == Outcome.DEDUPED) {
                        deduped++;
                    }
                } catch (Exception ex) {
                    failed++;
                    log.error("[{}] 处理失败: {}", agg.getFingerprint(), ex.getMessage(), ex);
                }
            }
            saveCursor(to);
            summary.put("status", "OK");
            summary.put("window", SlsErrorPuller.format(from) + " ~ " + SlsErrorPuller.format(to));
            summary.put("events", events.size());
            summary.put("fingerprints", aggs.size());
            summary.put("pushed", pushed);
            summary.put("deduped", deduped);
            summary.put("failed", failed);
            log.info("本轮完成: {}", summary);
        } catch (Exception ex) {
            log.error("拉取失败(游标不推进): {}", ex.getMessage());
            summary.put("status", "PULL_FAILED");
            summary.put("error", ex.getMessage());
        } finally {
            running.set(false);
        }
        return summary;
    }

    enum Outcome {PUSHED, DEDUPED}

    Outcome processOne(FingerprintAggregator.AggregatedError agg) {
        // 降噪: 指纹在 re-push-hours 内推送过 -> 只累计
        Optional<Long> lastPush = ledger.lastPushTime(agg.getFingerprint());
        long nowSec = System.currentTimeMillis() / 1000;
        if (lastPush.isPresent() && nowSec - lastPush.get() < props.getDedup().getRePushHours() * 3600L) {
            ledger.bump(agg.getFingerprint(), agg.getCount(), agg.getLastSeen());
            log.info("[{}] 降噪: {}h 内已推送过, 仅累计计数({})", agg.getFingerprint(),
                    props.getDedup().getRePushHours(), agg.getCount());
            return Outcome.DEDUPED;
        }

        String afNo = reportWriter.nextAfNo();
        CodeContext ctx = contextProvider.build(agg);
        Optional<LlmDiagnosis> diagnosis = llmClient.diagnose(agg, ctx);
        // 工单与卡片引用的真实落盘路径(与 ReportWriter 写入位置一致)
        String reportPath = Path.of(props.getWorkdir(), "reports", afNo + ".md").toString();

        String card = cardBuilder.build(afNo, agg, ctx, diagnosis, reportPath);
        boolean sent = cardSender.send(card);
        reportWriter.write(afNo, agg, ctx, diagnosis, card);
        ledger.insert(afNo, agg, diagnosis, sent, reportPath);
        log.info("[{}] 完成: 诊断={} 推送={}", afNo,
                diagnosis.isPresent() ? diagnosis.get().confidenceLabel() : "无", sent);
        return Outcome.PUSHED;
    }

    private long loadCursor(long defaultBackSec, long now) {
        try {
            Path state = Path.of(props.getWorkdir(), "state.json");
            if (Files.exists(state)) {
                Map<String, Object> m = mapper.readValue(state.toFile(), Map.class);
                Object v = m.get("lastPullTime");
                if (v instanceof Number n) {
                    return n.longValue();
                }
            }
        } catch (Exception ex) {
            log.warn("游标读取失败, 使用回看窗口: {}", ex.getMessage());
        }
        return now - defaultBackSec;
    }

    private void saveCursor(long toSec) {
        try {
            Path dir = Path.of(props.getWorkdir());
            Files.createDirectories(dir);
            Path state = dir.resolve("state.json");
            mapper.writeValue(state.toFile(), Map.of("lastPullTime", toSec));
        } catch (Exception ex) {
            log.error("游标保存失败: {}", ex.getMessage());
        }
    }
}
