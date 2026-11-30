package com.weizy.autofix.dingtalk;

import com.weizy.autofix.dingtalk.ReplyIntentParser.Action;
import com.weizy.autofix.dingtalk.ReplyIntentParser.Intent;
import com.weizy.autofix.exempt.ExemptScope;
import com.weizy.autofix.exempt.ExemptionStore;
import com.weizy.autofix.ledger.FixRecordStore;
import com.weizy.autofix.ledger.FixRecordStore.FixRecord;
import com.weizy.autofix.ledger.ResolveStatus;
import com.weizy.autofix.replay.PatchReplayService;
import com.weizy.autofix.replay.RecheckService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 群消息命令路由: 把解析出的意图映射到已有服务方法, 不造新逻辑。
 * 同步动作(状态/豁免/复查)直接返回结果文本; DELIVER 是分钟级异步, 由 Consumer 单独处理。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ReplyCommandService {

    private final FixRecordStore ledger;
    private final ExemptionStore exemptions;
    private final PatchReplayService replayService;
    private final RecheckService recheckService;

    /** 执行同步命令, 返回回复文本 */
    public String execute(Intent intent) {
        if (intent.action() == Action.HELP || intent.action() == Action.UNKNOWN) {
            return helpText();
        }
        if (intent.action() == Action.PENDING_RELEASE) {
            return pendingRelease();
        }
        if (intent.action() == Action.SERVICE_EXEMPT) {
            return serviceExempt(intent.target());
        }
        if (intent.needsAfNo() && (intent.afNo() == null || intent.afNo().isBlank())) {
            return "请带上工单号, 例: 豁免 AF-20261130-593 历史逻辑不动";
        }
        String afNo = intent.afNo();
        Optional<FixRecord> rec = ledger.byAfNo(afNo);
        if (rec.isEmpty()) {
            return "找不到工单 " + afNo + "，请确认工单号。";
        }
        FixRecord r = rec.get();

        return switch (intent.action()) {
            case EXEMPT -> doExempt(r, intent.note());
            case RESOLVED -> doStatus(r, ResolveStatus.RESOLVED, intent.note());
            case DEPLOYED -> doDeployed(afNo);
            case FIXING -> doStatus(r, ResolveStatus.FIXING, intent.note());
            case IGNORED -> doStatus(r, ResolveStatus.IGNORED, intent.note());
            case WONTFIX -> doStatus(r, ResolveStatus.WONTFIX, intent.note());
            case RECHECK -> doRecheck(afNo, intent.window());
            case DELIVER -> null; // 异步, 由 Consumer 处理
            default -> helpText();
        };
    }

    /** 异步交付(分钟级): 返回结果文本供 Consumer 推送 */
    public String executeDeliver(String afNo) {
        Optional<FixRecord> rec = ledger.byAfNo(afNo);
        if (rec.isEmpty()) {
            return "找不到工单 " + afNo;
        }
        PatchReplayService.ReplayResult r = replayService.deliver(afNo);
        StringBuilder sb = new StringBuilder();
        sb.append("【交付结果】").append(afNo).append("\n");
        sb.append("状态: ").append(r.outcome()).append("\n");
        if (r.mrUrl() != null && !r.mrUrl().isBlank()) {
            sb.append("MR: ").append(r.mrUrl()).append("\n");
            sb.append("请人工审查后合并。");
        } else if (r.branchName() != null) {
            sb.append("分支: ").append(r.branchName()).append("\n");
        }
        if (r.note() != null) {
            sb.append("说明: ").append(r.note());
        }
        return sb.toString();
    }

    private String doExempt(FixRecord r, String note) {
        if (r.status() == ResolveStatus.EXEMPTED) {
            return r.afNo() + " 已是 EXEMPTED 状态, 无需重复操作。";
        }
        String reason = note == null || note.isBlank() ? "群消息豁免" : note;
        boolean marked = ledger.markStatus(r.fingerprint(), ResolveStatus.EXEMPTED, reason);
        Optional<ExemptionStore.Rule> rule = exemptions.sinkLocation(r.anchorKey(), reason);
        StringBuilder sb = new StringBuilder();
        sb.append("✅ 已豁免 ").append(r.afNo()).append("\n");
        sb.append("原因: ").append(reason).append("\n");
        rule.ifPresentOrElse(
                rl -> sb.append("沉淀规则: ").append(rl.label()),
                () -> sb.append("(无锚点, 未沉淀 LOCATION 规则)"));
        return sb.toString();
    }

    private String doStatus(FixRecord r, ResolveStatus target, String note) {
        if (r.status() == target) {
            return r.afNo() + " 已是 " + target + " 状态。";
        }
        String reason = note == null || note.isBlank() ? "群消息标记" : note;
        boolean ok = ledger.markStatus(r.fingerprint(), target, reason);
        return ok ? "✅ 已标记 " + r.afNo() + " → " + target
                : "❌ 标记失败(台账写入异常), 请重试。";
    }

    private String doRecheck(String afNo, String window) {
        RecheckService.RecheckBatch batch = recheckService.recheck(List.of(afNo), window, true);
        if (!"OK".equals(batch.outcome())) {
            return "复查未执行: " + batch.error();
        }
        RecheckService.RecheckResult r = batch.results().get(0);
        return "【复查】" + afNo + "\n判定: " + r.verdict()
                + "\n命中: " + r.recentHits() + " 次"
                + "\n建议: " + r.recommendedAction()
                + "\n理由: " + r.reason();
    }

    private String serviceExempt(String service) {
        if (service == null || service.isBlank()) {
            return "请指定服务名, 例: 工程豁免 cloudonlineapi";
        }
        // 对该服务所有 OPEN/RECURRED 工单沉淀 LOCATION 规则
        List<FixRecord> open = ledger.currentSnapshot().stream()
                .filter(r -> service.equals(r.service()))
                .filter(r -> r.status() == ResolveStatus.OPEN || r.status() == ResolveStatus.RECURRED)
                .toList();
        if (open.isEmpty()) {
            return service + " 当前无 OPEN/RECURRED 工单, 无需豁免。";
        }
        int count = 0;
        for (FixRecord r : open) {
            if (r.anchorKey() != null && !r.anchorKey().isBlank()) {
                exemptions.sinkLocation(r.anchorKey(), "工程级豁免: " + service);
                ledger.markStatus(r.fingerprint(), ResolveStatus.EXEMPTED, "工程级豁免: " + service);
                count++;
            }
        }
        return "✅ 已豁免 " + service + " 的 " + count + " 条工单(沉淀 LOCATION 规则)。";
    }

    private String doDeployed(String afNo) {
        boolean ok = ledger.markDeployed(afNo);
        if (!ok) {
            return "❌ 部署标记失败, 请重试。";
        }
        return "✅ 已标记 " + afNo + " 部署到生产。\n" +
                "进入生产观测期: 72h 无复现→SILENT→7天→RESOLVED 自动闭环。";
    }

    private String pendingRelease() {
        List<FixRecordStore.PendingProduction> items = ledger.pendingProduction();
        if (items.isEmpty()) {
            return "当前无待上线工单。";
        }
        // 按服务分组
        Map<String, List<FixRecordStore.PendingProduction>> byService = new java.util.LinkedHashMap<>();
        for (FixRecordStore.PendingProduction p : items) {
            byService.computeIfAbsent(p.service(), k -> new java.util.ArrayList<>()).add(p);
        }
        StringBuilder sb = new StringBuilder("【待上线清单】");
        sb.append(items.size()).append(" 条\n\n");
        byService.forEach((svc, list) -> {
            sb.append("📁 ").append(svc).append(" (").append(list.size()).append("条)\n");
            for (FixRecordStore.PendingProduction p : list) {
                sb.append("  · ").append(p.afNo());
                if (p.branchName() != null) {
                    sb.append(" → ").append(p.branchName());
                }
                if (p.mrCreated()) {
                    sb.append(" [MR已建]");
                }
                sb.append(" [").append(p.resolveStatus()).append("]\n");
            }
            sb.append("\n");
        });
        sb.append("上线后回复: 已上线 AF-xxx 进入观测期。");
        return sb.toString();
    }

    private String helpText() {
        return """
                AutoFix 群消息命令:
                · 豁免 AF-xxx [原因] — 标记豁免+沉淀规则
                · 已解决 AF-xxx — 标记 RESOLVED
                · 直接修 AF-xxx — 触发补丁交付(分钟级)
                · 复查 AF-xxx [7d] — 重扫最近日志+代码判定
                · 处理中 AF-xxx — 标记 FIXING
                · 误报 AF-xxx — 标记 IGNORED
                · 已上线 AF-xxx — 标记已部署生产, 进入观测期
                · 待上线 — 显示待发布清单(按服务分组)
                · 工程豁免 <服务名> — 批量豁免该服务工单
                · 帮助 — 显示本提示
                所有命令需 @机器人 发送。""";
    }
}