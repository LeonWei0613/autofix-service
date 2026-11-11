package com.weizy.autofix.card;

import com.weizy.autofix.common.AdminBase;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * 交付通知: 补丁链路真的在远端留下了东西(分支 / MR)时, 告诉群里的人"有活等你接手"。
 *
 * <h2>为什么必须独立于诊断卡片</h2>
 * {@code AutoFixPipeline} 是**先推诊断卡片(:417)再跑补丁链路(:425)**, 而
 * {@code CardBuilder.build} 的签名里根本没有 PatchFlowResult——诊断卡片构造时,
 * 补丁结果还不存在。这个顺序本身是对的(注释写明"推送不可逆必须先发生"),
 * 但后果是: **修复结果只落在台账列、报告文件、admin API 三个"要主动去查"的地方,
 * 没有任何推送告诉人"这条已经有 MR 等你合并了"**。
 *
 * 于是 MR 会静默烂掉——没人知道要合, 更没人知道合并后还要调 {@code /admin/{afNo}/merged}
 * 闭环台账; 工单永远停在 OPEN, 复现时继续按退避提醒, 日报的"待处理"永远不降。
 * 2026-11-10 首次真实交付(MR 310)就处在这个状态: 建好了、可合并, 但除对话双方外无人知晓。
 *
 * <h2>为什么放在 PatchFlow 而不是两个调用方</h2>
 * ⑥ 是远端产物诞生的**唯一地点**。放在这里, 任何现有或将来的调用方都不可能漏推;
 * 而回放通道天然被排除——它 pipelineDryRun=true, 永远走不到 ⑥。
 * 若改成在 AutoFixPipeline 与 PatchReplayService 各推一次, 除了重复代码,
 * 还会逼 PatchReplayService 持有卡片协作者(它有一条测试专门钉住"不持有")。
 *
 * <h2>只对 MR_CREATED / MR_FALLBACK 推送</h2>
 * 判据是**"远端是否留下了需要人接手的东西"**, 不是"补丁链路是否跑过":
 * - {@code PATCHED}: dry-run 的产物, 没有任何东西需要人做 → 推了就是噪声;
 * - {@code REVIEW_FAILED / REDLINE / INFRA_FAILED / ABORTED}: 诊断卡片已经发过了,
 *   失败细节在报告里, 群里不需要第二条坏消息(失败面由日报聚合, 见 DigestService)。
 *
 * 推送失败只记日志、不抛异常: 交付已经成功了, 不能因为通知没发出去就把整条链路判失败
 * (那会让台账与远端状态和 outcome 不一致, 更难查)。
 */
@Slf4j
@Component
public class DeliveryNotifier {

    /** 钉钉通知栏标题: 与诊断卡片区分开, 见 DingTalkCardSender.send(markdown, title) */
    static final String CARD_TITLE = "AutoFix 交付";
    /** 行尾两空格 = 钉钉换行; 与 CardBuilder 共用同一份常量 */
    private static final String BR = DingMarkdown.BR;

    private final DingTalkCardSender sender;
    private final AdminBase adminBase;

    public DeliveryNotifier(DingTalkCardSender sender, AdminBase adminBase) {
        this.sender = sender;
        this.adminBase = adminBase;
    }

    /**
     * 交付通知所需的最小事实集。
     *
     * 用 record 而不是直接收 {@code PatchFlow.PatchFlowResult}: 那会让 card 包反向依赖 patch 包,
     * 而 PatchFlow 又要依赖本类, 形成包级循环依赖(能编译, 但两个包再也拆不开)。
     */
    public record Delivery(String afNo, String service, String outcome, String title,
                           String branchName, String mrUrl, String radius,
                           int reviewRounds, String note, String reportPath) {

        /** 只有远端真的留下了需要人接手的东西才值得推送 */
        public boolean notifiable() {
            return "MR_CREATED".equals(outcome) || "MR_FALLBACK".equals(outcome);
        }

        public boolean mrCreated() {
            return "MR_CREATED".equals(outcome);
        }
    }

    /**
     * @return 是否真的推送成功(调用方只用于记日志, 不作为链路成败判据)
     */
    public boolean notify(Delivery d) {
        if (d == null || !d.notifiable()) {
            return false;
        }
        try {
            String card = build(d);
            boolean sent = sender.send(card, CARD_TITLE);
            log.info("[{}] 交付通知{}: outcome={} branch={} mr={}",
                    d.afNo(), sent ? "已推送" : "推送失败(交付本身不受影响)",
                    d.outcome(), d.branchName(), d.mrUrl());
            return sent;
        } catch (Exception ex) {
            // 兜底在这里而不是调用方: 此时分支/MR **已经在远端了**,
            // 通知失败绝不能把整条链路判失败——那会让 outcome 与远端真实状态不一致,
            // 排查时更难对账(看到 ABORTED 却去仓库里发现分支存在)
            log.error("[{}] 交付通知异常(交付本身不受影响): {}", d.afNo(), ex.getMessage(), ex);
            return false;
        }
    }

    String build(Delivery d) {
        StringBuilder sb = new StringBuilder();
        sb.append("### AutoFix 交付 #").append(DingMarkdown.escape(d.afNo())).append('\n');
        sb.append('\n');
        // 首行就说清"要不要你动手": 群里消息多, 决定动作的信息必须在折叠线以上
        if (d.mrCreated()) {
            sb.append("> **MR 已创建, 等待人工审阅合并**\n\n");
        } else {
            sb.append("> **分支已推送, 但 MR 未创建(降级), 需人工建 MR**\n\n");
        }
        sb.append("**服务**: ").append(DingMarkdown.escape(d.service())).append(BR);
        if (d.title() != null && !d.title().isBlank()) {
            sb.append("**修复**: ").append(DingMarkdown.escape(d.title())).append(BR);
        }
        if (d.radius() != null && !d.radius().isBlank()) {
            sb.append("**变更半径**: ").append(DingMarkdown.escape(d.radius())).append(BR);
        }
        sb.append("**审查**: ").append(d.reviewRounds()).append(" 轮全绿(证据链见报告)").append(BR);
        if (d.branchName() != null && !d.branchName().isBlank()) {
            sb.append("**分支**: ").append(DingMarkdown.escape(d.branchName())).append(BR);
        }
        if (d.note() != null && !d.note().isBlank()) {
            sb.append("**说明**: ").append(DingMarkdown.escape(d.note())).append(BR);
        }

        sb.append('\n').append("#### 需要你做的").append('\n');
        if (d.mrCreated()) {
            sb.append("1. 审阅并合并 MR(链接不可点时复制到浏览器):\n");
        } else {
            sb.append("1. 到仓库手工建 MR 到 b_merge(下面是入口链接):\n");
        }
        // 链接**不过 escape()**: escape 会把 [] 换成中文括号, 而 MR_FALLBACK 时 mrUrl 存的
        // 是一段含仓库入口的说明文本, 转义后链接就点不动了。链接必须逐字保真才能复制
        sb.append(d.mrUrl() == null || d.mrUrl().isBlank() ? "(无链接, 见报告)" : d.mrUrl()).append(BR);
        // 这一步必须写全 by 参数: /merged 的 by 是 @RequestParam 必填,
        // 少写会 400, 而人看到 400 通常就放弃了 —— 台账于是永远停在 OPEN
        sb.append("2. 合并后回填台账(否则工单永远算\"待处理\", 复现时还会继续提醒):\n");
        sb.append("```\ncurl -X POST '")
                .append(adminBase.admin(d.afNo() + "/merged?by=<你的名字>"))
                .append("'\n```").append(BR);

        if (d.reportPath() != null && !d.reportPath().isBlank()) {
            sb.append('\n').append("完整报告(补丁原文与审查证据链): ")
                    .append(DingMarkdown.escape(d.reportPath())).append(BR);
        }
        return DingMarkdown.fit(sb.toString());
    }
}
