package com.weizy.autofix.digest;

import com.weizy.autofix.card.DingMarkdown;
import com.weizy.autofix.card.DingTalkCardSender;
import com.weizy.autofix.common.AdminBase;
import com.weizy.autofix.config.AutoFixProperties;
import com.weizy.autofix.exempt.ExemptionStore;
import com.weizy.autofix.ledger.FixRecordStore;
import com.weizy.autofix.ledger.FixRecordStore.FixRecord;
import com.weizy.autofix.ledger.FixRecordStore.Stats;
import com.weizy.autofix.ledger.PatternLibrary;
import com.weizy.autofix.ledger.ResolveStatus;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 每日汇总卡片。
 *
 * 为什么需要它: 钉钉 webhook 自定义机器人**只能发送, 没有更新也没有撤回接口**,
 * 已经躺在群里的诊断卡片物理上改不了。所以"这个问题解决了没有"永远无法回写到原卡片,
 * 唯一可行的办法是每天补发一张全局快照, 让人一眼看清还有哪些事压在手上。
 *
 * 它同时承担了另一个职责: 让**静默的降噪机制变得可见**。退避、豁免、自动静默都是"少发消息",
 * 而少发消息最坏的失效方式是彻底不发消息 —— 日报每天准时出现, 本身就是拉取与推送链路还活着的证据。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class DigestService {

    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("yyyy-MM-dd");
    private static final String BR = DingMarkdown.BR;

    private final AutoFixProperties props;
    private final FixRecordStore ledger;
    private final ExemptionStore exemptions;
    private final DingTalkCardSender cardSender;
    private final AdminBase adminBase;
    private final PatternLibrary patternLibrary;

    @Scheduled(cron = "${autofix.digest.cron:0 0 9 * * ?}")
    public void scheduled() {
        if (!props.getDigest().isEnabled()) {
            return;
        }
        send();
    }

    /** 生成并推送日报; 返回摘要供 /admin/digest 回显 */
    public Map<String, Object> send() {
        Map<String, Object> out = new LinkedHashMap<>();
        Stats stats = ledger.stats();
        List<FixRecord> snapshot = ledger.currentSnapshot();
        // sendWhenEmpty=false 时安静跳过; 默认仍发 —— 一张"今天没有未关闭项"的卡片
        // 比没有卡片更有价值, 因为它证明了系统确实在跑
        if (nothingPending(stats) && !props.getDigest().isSendWhenEmpty()) {
            out.put("skipped", "无未关闭项且 digest.send-when-empty=false");
            return out;
        }
        String card = render(stats, snapshot);
        Path saved = archive(card);
        boolean sent = cardSender.send(card);
        out.put("sent", sent);
        out.put("chars", card.length());
        out.put("pending", stats.open() + stats.recurred());
        out.put("fixing", stats.fixing());
        out.put("silent", stats.silent());
        out.put("recurred", stats.recurred());
        if (saved != null) {
            out.put("archive", saved.toString());
        }
        log.info("日报推送={}: 待处理{} 复发{} 处理中{} 待确认{}", sent,
                stats.open(), stats.recurred(), stats.fixing(), stats.silent());
        return out;
    }

    /** 只生成不推送: 调格式时用它, 免得每改一次就往群里发一张 */
    public String preview() {
        return render(ledger.stats(), ledger.currentSnapshot());
    }

    private boolean nothingPending(Stats s) {
        return s.open() == 0 && s.recurred() == 0 && s.fixing() == 0 && s.silent() == 0;
    }

    String render(Stats stats, List<FixRecord> snapshot) {
        int top = Math.max(1, props.getDigest().getTopStale());
        StringBuilder sb = new StringBuilder();
        sb.append("### AutoFix 日报 · ").append(LocalDateTime.now().format(DAY)).append('\n');

        // 总览放最前: 群里多数人只会读前两行, 数字必须在最显眼处
        sb.append("**待处理** ").append(stats.open() + stats.recurred())
                .append("(其中复发 ").append(stats.recurred()).append(')')
                .append(" | **处理中** ").append(stats.fixing())
                .append(" | **待确认已解决** ").append(stats.silent()).append(BR);
        sb.append("**已解决** ").append(stats.resolved())
                .append(" | **误报** ").append(stats.ignored())
                .append(" | **不修** ").append(stats.wontfix())
                .append(" | **豁免** ").append(stats.exempted()).append(BR);
        sb.append("**误报率** ").append(stats.falsePositiveRate())
                .append(" | **治理率** ").append(stats.resolveRate())
                .append(" | **累计命中** ").append(stats.totalHits()).append(" 次").append(BR);
        if (stats.archived() > 0) {
            // 归档行不进下面任何分节(它们指纹失配, 人对着也做不了什么),
            // 但台账里确实存在 —— 完全不提的话, 有人直接查 sqlite 会发现数字对不上,
            // 以为日报把数据丢了
            sb.append("另有 ").append(stats.archived())
                    .append(" 条指纹算法变更前的旧记录已归档(不计入上述统计; 同一问题若仍在报错会重新开单)")
                    .append(BR);
        }

        section(sb, "🔁 复发(此前已下结论却又出现, 优先看)", byStatus(snapshot, ResolveStatus.RECURRED), -1);
        section(sb, "🐢 长期未修(按首次发现排序)", stalest(byStatus(snapshot, ResolveStatus.OPEN)), top);
        section(sb, "⏳ 待确认已解决(自动探测, 需人工点头)", byStatus(snapshot, ResolveStatus.SILENT), -1);
        section(sb, "🔧 处理中", byStatus(snapshot, ResolveStatus.FIXING), -1);
        exemptSection(sb, stats, top);
        patternSection(sb);

        sb.append('\n').append("标记: curl -X POST '")
                .append(adminBase.admin("{工单号}/status?to=RESOLVED")).append("'").append(BR);
        sb.append("台账: curl '").append(adminBase.admin("ledger"))
                .append("' | 预览: ").append(adminBase.host()).append("/admin/digest/preview");
        return DingMarkdown.fit(sb.toString());
    }

    /** 一个状态分节; 空节整节不显示(每天列八个"无"没人会读); limit<0 表示全列 */
    private void section(StringBuilder sb, String title, List<FixRecord> rows, int limit) {
        if (rows.isEmpty()) {
            return;
        }
        sb.append('\n').append("#### ").append(title).append(' ').append(rows.size()).append(" 个");
        if (limit > 0 && rows.size() > limit) {
            sb.append("(仅列最久的 ").append(limit).append(" 个)");
        }
        sb.append('\n');
        int shown = limit > 0 ? Math.min(limit, rows.size()) : rows.size();
        for (int i = 0; i < shown; i++) {
            sb.append("> ").append(line(rows.get(i))).append(BR);
        }
    }

    /** 一行一个问题: 工单号 + 服务 + 异常简名 + 位置 + 累计/提醒次数 + 挂了几天 */
    private String line(FixRecord r) {
        String cls = r.exception() == null ? "?"
                : r.exception().substring(r.exception().lastIndexOf('.') + 1);
        long nowSec = System.currentTimeMillis() / 1000;
        long days = r.firstSeen() > 0 ? (nowSec - r.firstSeen()) / 86400 : 0;
        StringBuilder s = new StringBuilder();
        s.append(DingMarkdown.escape(r.afNo())).append(" · ")
                .append(DingMarkdown.escape(r.service())).append(" · ")
                .append(DingMarkdown.escape(cls)).append(" · ")
                .append(DingMarkdown.escape(r.location() == null ? "?" : r.location()))
                .append(" · 累计").append(r.hitCount()).append("次");
        if (r.pushCount() > 1) {
            s.append(" · 已提醒").append(r.pushCount()).append("次");
        }
        if (days > 0) {
            s.append(" · 挂了").append(days).append("天");
        }
        return s.toString();
    }

    /**
     * 豁免分节 + 占比告警。
     *
     * 豁免项不进"待修问题"统计(工具判对了, 只是业务上不可动), 但必须持续可见:
     * 一条过宽的规则悄悄吞掉八成错误时, 台账上一切正常、群里一片安静,
     * 而这个系统实际上已经名存实亡了。
     */
    private void exemptSection(StringBuilder sb, Stats stats, int top) {
        long exemptHits = exemptions.totalHits();
        int enabled = exemptions.enabledCount();
        // 有启用规则就必须出这一节, 哪怕一次都没命中。两个理由:
        //   ① 刚加完规则的人需要从日报确认它真的被加载了, 否则只能去翻日志;
        //   ② recordHit 写库失败时只 warn 不抛, 事件其实已被吞掉而 totalHits 仍是 0 ——
        //      那恰恰是"系统名存实亡"最该暴露的时刻, 不能被 early return 藏起来。
        if (enabled == 0 && exemptHits == 0 && stats.exempted() == 0) {
            return;
        }
        List<ExemptionStore.Rule> rules = exemptions.topHits(top);
        // 分母是"系统看见的全部错误"= 豁免吞掉的 + 进过台账的
        long seen = exemptHits + stats.totalHits();
        int percent = seen == 0 ? 0 : (int) Math.round(exemptHits * 100.0 / seen);
        sb.append('\n').append("#### 🛡 豁免(不治理, 不计入误报率)");
        if (exemptHits > 0) {
            sb.append(" 累计吞掉 ").append(exemptHits).append(" 次");
        } else if (enabled > 0) {
            sb.append(" 启用 ").append(enabled).append(" 条规则, 尚未吞掉任何事件");
        }
        sb.append('\n');
        for (ExemptionStore.Rule r : rules) {
            sb.append("> ").append(DingMarkdown.escape(r.label()))
                    .append(" · ").append(r.hitCount()).append("次 · ")
                    .append(DingMarkdown.escape(r.reason())).append(BR);
        }
        if (rules.isEmpty()) {
            // topHits 只列命中过的。这里不再补文案: 标题行已经说了"启用 N 条规则,
            // 尚未吞掉任何事件", 再列一遍是重复; 也没占比可算("占 0%" 无信息量)
            return;
        }
        int threshold = props.getExempt().getAlertRatioPercent();
        if (percent >= threshold) {
            sb.append("> ⚠️ 豁免占全部命中 ").append(percent).append("%, 已超阈值 ").append(threshold)
                    .append("% —— 请复核规则是否过宽").append(BR);
        } else {
            sb.append("> 占全部命中 ").append(percent).append("%(告警阈值 ").append(threshold).append("%)")
                    .append(BR);
        }
    }

    /**
     * 模式库分节: 让「模式库有没有在起作用」变成日报可见的信号。
     *
     * 命中计数是内存态(自本次启动起计, 重启清零)——跨重启的成熟度统计
     * 是 pattern_case 表(V2.2)的职责, 两个口径不混用, 这里如实标注。
     * 启用模式但零命中也出节: 和豁免节同理, 加完种子模式的人需要
     * 从日报确认它被加载且口径能对上, 而不是去翻启动日志。
     */
    private void patternSection(StringBuilder sb) {
        if (!patternLibrary.enabled()) {
            return;
        }
        PatternLibrary.PatternStats st = patternLibrary.stats(props.getDigest().getTopStale());
        if (st.active() == 0 && st.retired() == 0 && st.lookups() == 0) {
            return;
        }
        sb.append('\n').append("#### 📚 模式库(已知问题, 命中注入诊断)");
        sb.append(" 启用 ").append(st.active()).append(" 条");
        if (st.retired() > 0) {
            sb.append("(另退役 ").append(st.retired()).append(" 条)");
        }
        if (st.lookups() > 0) {
            sb.append(" · 本次启动以来处理 ").append(st.lookups())
                    .append(" 个指纹, 命中 ").append(st.matches())
                    .append("(").append(st.matchPercent()).append("%)");
        }
        sb.append('\n');
        for (PatternLibrary.PatternStats.Hit h : st.topHits()) {
            sb.append("> ").append(DingMarkdown.escape(h.problemType())).append(" · ")
                    .append(h.count()).append("次 · ")
                    .append(DingMarkdown.escape(simpleAnchor(h.key()))).append(BR);
        }
        if (st.lookups() > 0) {
            sb.append("> 计数为内存态(重启清零); 成熟度持久化在 V2.2 pattern_case 落地").append(BR);
        }
    }

    /** pattern_key 的锚点段压缩成简名(日报一行装得下): 异常#包..类#方法 -> 类#方法 */
    private String simpleAnchor(String patternKey) {
        int first = patternKey.indexOf('#');
        if (first < 0) {
            return patternKey;
        }
        String anchor = patternKey.substring(first + 1);
        return anchor.substring(anchor.lastIndexOf('.') + 1);
    }

    private List<FixRecord> byStatus(List<FixRecord> snapshot, ResolveStatus st) {
        List<FixRecord> out = new ArrayList<>();
        for (FixRecord r : snapshot) {
            if (r.status() == st) {
                out.add(r);
            }
        }
        return out;
    }

    /**
     * 最久未修的排前面。不按更新时间排: 日报的价值在于把"没人管的老人"顶到眼前,
     * 而最近刚被 bump 过的问题往往正是有人在跟的。
     */
    private List<FixRecord> stalest(List<FixRecord> rows) {
        List<FixRecord> out = new ArrayList<>(rows);
        out.sort(Comparator.comparingLong(FixRecord::firstSeen));
        return out;
    }

    /**
     * 落一份日报到本地。钉钉消息既不可撤回也查不到历史, 只有落盘才能事后核对
     * "那天到底播了什么数字" —— 对数字有争议时这是唯一的证据。
     */
    private Path archive(String card) {
        try {
            Path dir = Path.of(props.getWorkdir(), "reports", "digest");
            Files.createDirectories(dir);
            Path f = dir.resolve("DIGEST-" + LocalDateTime.now().format(TS) + ".md");
            Files.writeString(f, card, StandardCharsets.UTF_8);
            return f;
        } catch (Exception ex) {
            // 归档失败不该影响推送: 少一份本地副本, 远不如漏播一天的日报严重
            log.warn("日报归档失败: {}", ex.getMessage());
            return null;
        }
    }
}
